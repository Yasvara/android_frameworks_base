/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.effects

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.media.AudioManager
import android.net.Uri
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.compose.runtime.Immutable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.yasvara.theme.YasThemeRepository
import java.io.File
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

@Immutable
data class YasNavbarConfig(
    val style: String = "stock",
    val pillLengthDp: Float = 108f,
    val pillThicknessDp: Float = 4f,
    val bottomOffsetDp: Float = 10f,
    val cornerRadiusDp: Float = -1f,
    val pillOpacity: Int = 85,
    val hideImeSpace: Boolean = false,
    val showImeArrows: Boolean = false,
) {
    val isCustomized: Boolean
        get() =
            style != "stock" ||
                pillLengthDp != 108f ||
                pillThicknessDp != 4f ||
                bottomOffsetDp != 10f ||
                cornerRadiusDp >= 0f ||
                pillOpacity != 85

    companion object {
        val DEFAULT = YasNavbarConfig()
        private val STYLES = setOf("stock", "capsule", "split", "dot", "glow", "hairline")

        fun parse(obj: JSONObject?): YasNavbarConfig {
            if (obj == null) return DEFAULT
            val style =
                obj.optString("style", "stock").trim().lowercase().takeIf { it in STYLES }
                    ?: "stock"
            val rawLen = obj.optDouble("pillLengthDp", 108.0)
            val pillLengthDp =
                if (rawLen.isNaN()) 108f else rawLen.toFloat().coerceIn(24f, 240f)
            val rawThick = obj.optDouble("pillThicknessDp", 4.0)
            val pillThicknessDp =
                if (rawThick.isNaN()) 4f else rawThick.toFloat().coerceIn(1.5f, 10f)
            val rawOffset = obj.optDouble("bottomOffsetDp", 10.0)
            val bottomOffsetDp =
                if (rawOffset.isNaN()) 10f else rawOffset.toFloat().coerceIn(2f, 20f)
            val cornerRadiusDp =
                if (obj.has("cornerRadiusDp")) {
                    val rawRadius = obj.optDouble("cornerRadiusDp", -1.0)
                    if (rawRadius.isNaN() || rawRadius < 0.0) -1f
                    else rawRadius.toFloat().coerceIn(0f, 10f)
                } else {
                    -1f
                }
            return YasNavbarConfig(
                style = style,
                pillLengthDp = pillLengthDp,
                pillThicknessDp = pillThicknessDp,
                bottomOffsetDp = bottomOffsetDp,
                cornerRadiusDp = cornerRadiusDp,
                pillOpacity = obj.optInt("pillOpacity", 85).coerceIn(0, 100),
                hideImeSpace = obj.optBoolean("hideImeSpace", false),
                showImeArrows = obj.optBoolean("showImeArrows", false),
            )
        }
    }
}

@Immutable
data class YasTransitionsConfig(
    val screenOff: String = "aosp",
    val screenOn: String = "aosp",
    val edgeLighting: Boolean = false,
) {
    companion object {
        val DEFAULT = YasTransitionsConfig()
        private val OFF_STYLES =
            setOf("aosp", "crt_h", "crt_v", "scale", "iris", "shutter", "blur_fade")
        private val ON_STYLES =
            setOf("aosp", "bloom_power", "bloom_udfps", "fade_zoom", "iris_open", "curtain_lift")

        fun parse(obj: JSONObject?): YasTransitionsConfig {
            if (obj == null) return DEFAULT
            return YasTransitionsConfig(
                screenOff = obj.optString("screenOff", "aosp").takeIf { it in OFF_STYLES } ?: "aosp",
                screenOn = obj.optString("screenOn", "aosp").takeIf { it in ON_STYLES } ?: "aosp",
                edgeLighting = obj.optBoolean("edgeLighting", false),
            )
        }
    }
}

@Immutable
data class YasUdfpsConfig(
    val icon: String = "aosp",
    val animation: String = "none",
    val customUri: String = "",
    val color: Int = 0,
) {
    val isCustomActive: Boolean
        get() = icon != "aosp" || animation != "none" || color != 0

    /** True when YasUdfpsOverlayView draws its own distinct interior artwork/image instead of stock AOSP glyph. */
    val replacesStockGlyph: Boolean
        get() = icon != "aosp"

    companion object {
        val DEFAULT = YasUdfpsConfig()
        private val ICONS =
            setOf(
                "aosp",
                "prism_ridges",
                "emerald_swirl",
                "dot_matrix",
                "circuit_hex",
                "minimal_core",
                "star_lens",
                "custom_image",
            )
        private val LEGACY_ICON_MAP =
            mapOf(
                "hyperos" to "prism_ridges",
                "coloros" to "emerald_swirl",
                "neon" to "dot_matrix",
                "minimal" to "minimal_core",
                "cyber" to "circuit_hex",
            )
        private val ANIMS =
            setOf(
                "none",
                "aurora_bloom",
                "starlight_burst",
                "neon_vortex",
                "liquid_ripple",
                "cyber_hex",
                "cosmos_nebula",
            )
        private val LEGACY_ANIM_MAP =
            mapOf(
                "pulse_ring" to "aurora_bloom",
                "warp_bloom" to "aurora_bloom",
                "prism_burst" to "starlight_burst",
                "iris_aperture" to "starlight_burst",
                "starlight_vortex" to "neon_vortex",
                "energy_helix" to "neon_vortex",
                "ripple_glass" to "liquid_ripple",
                "cyber_scan" to "cyber_hex",
                "radar_sweep" to "cyber_hex",
                "aura_glow" to "cosmos_nebula",
                "quantum_dots" to "cosmos_nebula",
            )

        fun parse(obj: JSONObject?): YasUdfpsConfig {
            if (obj == null) return DEFAULT
            val rawIcon = obj.optString("icon", "aosp").trim().lowercase()
            val mappedIcon = LEGACY_ICON_MAP[rawIcon] ?: rawIcon
            val icon = mappedIcon.takeIf { it in ICONS } ?: "aosp"
            val rawAnim = obj.optString("animation", "none").trim().lowercase()
            val mappedAnim = LEGACY_ANIM_MAP[rawAnim] ?: rawAnim
            val anim = mappedAnim.takeIf { it in ANIMS } ?: "none"
            val uri = obj.optString("customUri", "").take(256)
            val color = obj.optInt("color", 0)
            return YasUdfpsConfig(icon = icon, animation = anim, customUri = uri, color = color)
        }
    }
}

@Immutable
data class YasAodConfig(
    val mode: String = "partial",
    val clockMorph: String = "outline",
    val showBattery: Boolean = true,
    val showNotifications: Boolean = true,
    val signature: String = "",
    val accentColor: Int = 0,
    val clockFace: String = "same",
    val dateStyle: String = "same",
    val wallpaperMode: String = "",
    val wallpaperPath: String = "",
    val fullScreen: Boolean = false,
) {
    val effectiveFullScreen: Boolean
        get() = wallpaperMode == "fullscreen" || (wallpaperMode.isEmpty() && fullScreen)

    val isFullScreen: Boolean
        get() = effectiveFullScreen

    val effectiveWallpaperMode: String
        get() = wallpaperMode.ifEmpty { if (fullScreen) "fullscreen" else "partial" }

    companion object {
        val DEFAULT = YasAodConfig()
        private val MODES = setOf("partial", "fullscreen")
        private val WALLPAPER_MODES = setOf("partial", "fullscreen", "depth_oled", "custom")
        private val MORPHS = setOf("fade", "outline", "thin", "scale_glide")

        fun parse(obj: JSONObject?): YasAodConfig {
            if (obj == null) return DEFAULT
            val rawWallpaperMode = obj.optString("wallpaperMode", "").trim().lowercase()
            val wallpaperMode = rawWallpaperMode.takeIf { it in WALLPAPER_MODES } ?: ""
            val rawMode = obj.optString("mode", "").trim().lowercase()
            val fullScreen =
                if (obj.has("fullScreen")) {
                    obj.optBoolean("fullScreen", false)
                } else {
                    rawMode == "fullscreen" || wallpaperMode == "fullscreen"
                }
            val mode =
                when {
                    rawMode in MODES -> rawMode
                    wallpaperMode == "fullscreen" || fullScreen -> "fullscreen"
                    else -> "partial"
                }
            val morph = obj.optString("clockMorph", "outline").takeIf { it in MORPHS } ?: "outline"
            val clockFace =
                obj.optString("clockFace", "same").trim().ifEmpty { "same" }.take(32)
            val dateStyle =
                obj.optString("dateStyle", "same").trim().lowercase().ifEmpty { "same" }.take(32)
            val wallpaperPath = obj.optString("wallpaperPath", "").trim().take(256)
            return YasAodConfig(
                mode = mode,
                clockMorph = morph,
                showBattery = obj.optBoolean("showBattery", true),
                showNotifications = obj.optBoolean("showNotifications", true),
                signature = obj.optString("signature", "").take(64),
                accentColor = obj.optInt("accentColor", 0),
                clockFace = clockFace,
                dateStyle = dateStyle,
                wallpaperMode = wallpaperMode,
                wallpaperPath = wallpaperPath,
                fullScreen = fullScreen,
            )
        }
    }
}

@Immutable
data class YasSoundSuiteConfig(
    val preset: String = "aosp",
    val wakeEnabled: Boolean = false,
    val sleepEnabled: Boolean = true,
    val chargingEnabled: Boolean = true,
    val customWakePath: String = "",
) {
    val isCustomActive: Boolean
        get() = wakeEnabled || (preset != "aosp" && (sleepEnabled || chargingEnabled))

    companion object {
        val DEFAULT = YasSoundSuiteConfig()
        private val PRESETS = setOf("aosp", "hyperos", "coloros", "ios", "retro", "custom")

        fun parse(obj: JSONObject?): YasSoundSuiteConfig {
            if (obj == null) return DEFAULT
            return YasSoundSuiteConfig(
                preset = obj.optString("preset", "aosp").takeIf { it in PRESETS } ?: "aosp",
                wakeEnabled = obj.optBoolean("wakeEnabled", false),
                sleepEnabled = obj.optBoolean("sleepEnabled", true),
                chargingEnabled = obj.optBoolean("chargingEnabled", true),
                customWakePath = obj.optString("customWakePath", ""),
            )
        }
    }
}

@Immutable
data class YasLiveBootConfig(
    val enabled: Boolean = false,
    val showDmesg: Boolean = true,
    val showLogcat: Boolean = true,
    val colorCoded: Boolean = true,
    val minLevel: String = "V",
    val fontScale: Int = 1,
) {
    fun toPropValue(): String =
        if (!enabled) {
            "0"
        } else {
            val lvl = minLevel.uppercase().firstOrNull()?.takeIf { it in "VDIWE" } ?: 'V'
            val fs = fontScale.coerceIn(0, 2)
            "1:${if (showDmesg) 1 else 0}:${if (showLogcat) 1 else 0}:${if (colorCoded) 1 else 0}:$lvl:$fs"
        }

    companion object {
        val DEFAULT = YasLiveBootConfig()
        private val LEVELS = setOf("V", "D", "I", "W", "E")

        fun parse(obj: JSONObject?): YasLiveBootConfig {
            if (obj == null) return DEFAULT
            val lvl = obj.optString("minLevel", "V").uppercase().takeIf { it in LEVELS } ?: "V"
            return YasLiveBootConfig(
                enabled = obj.optBoolean("enabled", false),
                showDmesg = obj.optBoolean("showDmesg", true),
                showLogcat = obj.optBoolean("showLogcat", true),
                colorCoded = obj.optBoolean("colorCoded", true),
                minLevel = lvl,
                fontScale = obj.optInt("fontScale", 1).coerceIn(0, 2),
            )
        }
    }
}

/**
 * Process-wide live state for Yasvara SystemUI effects.
 * Zero allocations on hot draw paths; updated live from [YasSystemEffectsController].
 */
object YasSystemEffectsPolicy {
    val navbar = MutableStateFlow(YasNavbarConfig.DEFAULT)
    val transitions = MutableStateFlow(YasTransitionsConfig.DEFAULT)
    val udfps = MutableStateFlow(YasUdfpsConfig.DEFAULT)
    val udfpsFingerDown = MutableStateFlow(false)
    val aod = MutableStateFlow(YasAodConfig.DEFAULT)
    val lockChargingStyle = MutableStateFlow("none")
    val sounds = MutableStateFlow(YasSoundSuiteConfig.DEFAULT)
    val edgeLightingPulsing = MutableStateFlow(false)

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val navbarListeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

    @JvmStatic
    fun setUdfpsFingerDown(down: Boolean) {
        udfpsFingerDown.value = down
    }

    @JvmStatic
    val currentNavbar: YasNavbarConfig
        get() = navbar.value

    @JvmStatic
    val currentTransitions: YasTransitionsConfig
        get() = transitions.value

    @JvmStatic
    val currentUdfps: YasUdfpsConfig
        get() = udfps.value

    @JvmStatic
    val currentAod: YasAodConfig
        get() = aod.value

    @JvmStatic
    val currentLockChargingStyle: String
        get() = lockChargingStyle.value

    @JvmStatic
    fun suppressesStockLockSound(): Boolean {
        val cfg = sounds.value
        return cfg.preset != "aosp" && cfg.sleepEnabled
    }

    @JvmStatic
    fun setEdgeLightingPulsing(pulsing: Boolean) {
        if (!pulsing) {
            edgeLightingPulsing.value = false
        } else if (transitions.value.edgeLighting) {
            edgeLightingPulsing.value = true
        }
    }

    @JvmStatic
    fun addNavbarListener(listener: Runnable) {
        navbarListeners.addIfAbsent(listener)
    }

    @JvmStatic
    fun removeNavbarListener(listener: Runnable) {
        navbarListeners.remove(listener)
    }

    internal fun updateNavbar(cfg: YasNavbarConfig) {
        if (navbar.value == cfg) return
        navbar.value = cfg
        mainHandler.post { navbarListeners.forEach { it.run() } }
    }
}

/**
 * GPU-friendly zero-allocation renderer for custom Screen Off/On morphs inside [LightRevealScrim]:
 * - `crt_h` / `crt_v`: authentic phosphor beam collapse + glowing dot fade
 * - `scale`: crisp shrinking center aperture
 * - `blur_fade`: smooth deep vignette veil
 * - `bloom_power` / `bloom_udfps` / `fade_zoom`: radial wake bloom from hardware origin
 */
class YasLightRevealRenderer {
    private var lastAmount: Float = 1f
    private var lastDirectionDown: Boolean = false
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Yasvara: Cached unit-radius gradients + reusable Matrix for zero-alloc 120 Hz draw paths.
    private val gradientMatrix = Matrix()
    private val irisGradient =
        RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                Color.argb(215, 0, 0, 0),
                Color.BLACK,
            ),
            floatArrayOf(0f, 0.84f, 0.96f, 1f),
            Shader.TileMode.CLAMP,
        )
    private val wakeBloomGradient =
        RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(64, 0, 0, 0),
                Color.BLACK,
            ),
            floatArrayOf(0f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )

    /**
     * Draws custom morph if configured and active; returns `true` if handled, `false` to run stock
     * AOSP [LightRevealScrim] draw.
     */
    fun drawIfCustom(canvas: Canvas, width: Int, height: Int, revealAmount: Float): Boolean {
        val cfg = YasSystemEffectsPolicy.currentTransitions
        if (revealAmount != lastAmount) {
            lastDirectionDown = revealAmount < lastAmount
            lastAmount = revealAmount
        }
        // Full-Screen AOD preserves dimmed Lock Screen wallpaper instead of opaque pure black!
        val aodCfg = YasSystemEffectsPolicy.currentAod
        val style = if (lastDirectionDown) cfg.screenOff else cfg.screenOn
        if (aodCfg.isFullScreen && lastDirectionDown && revealAmount <= 0.12f) {
            val maxDim = (255f * 0.78f).toInt()
            val a = ((1f - revealAmount) * maxDim).toInt().coerceIn(0, maxDim)
            canvas.drawColor(Color.argb(a, 0, 0, 0))
            return true
        }
        if (style == "aosp") {
            return false
        }

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false
        if (revealAmount <= 0.001f) {
            canvas.drawColor(if (aodCfg.isFullScreen) Color.argb(200, 0, 0, 0) else Color.BLACK)
            return true
        }
        if (revealAmount >= 0.999f) {
            return true
        }

        when (style) {
            "crt_h" -> drawCrt(canvas, w, h, revealAmount, horizontal = true)
            "crt_v" -> drawCrt(canvas, w, h, revealAmount, horizontal = false)
            "scale" -> drawScaleAperture(canvas, w, h, revealAmount)
            "iris" -> drawIris(canvas, w, h, revealAmount, opening = false)
            "shutter" -> drawShutter(canvas, w, h, revealAmount)
            "blur_fade" -> {
                val a = ((1f - revealAmount) * (1f - revealAmount) * 255f).toInt().coerceIn(0, 255)
                maskPaint.color = Color.argb(a, 0, 0, 0)
                canvas.drawRect(0f, 0f, w, h, maskPaint)
                maskPaint.color = Color.BLACK
            }
            "bloom_power" -> drawWakeBloom(canvas, w, h, revealAmount, w, h * 0.36f)
            "bloom_udfps" -> drawWakeBloom(canvas, w, h, revealAmount, w * 0.5f, h * 0.84f)
            "fade_zoom" -> drawWakeBloom(canvas, w, h, revealAmount, w * 0.5f, h * 0.5f)
            "iris_open" -> drawIris(canvas, w, h, revealAmount, opening = true)
            "curtain_lift" -> drawShutter(canvas, w, h, revealAmount)
            else -> return false
        }
        return true
    }

    private fun drawIris(canvas: Canvas, w: Float, h: Float, amount: Float, opening: Boolean) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxR = kotlin.math.hypot(cx.toDouble(), cy.toDouble()).toFloat() * 1.06f
        val t = if (opening) 1f - (1f - amount) * (1f - amount) else amount * amount
        val r = (maxR * t).coerceAtLeast(1f)
        gradientMatrix.setScale(r, r)
        gradientMatrix.postTranslate(cx, cy)
        irisGradient.setLocalMatrix(gradientMatrix)
        glowPaint.alpha = 255
        glowPaint.shader = irisGradient
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        val rimA = (sin(amount * PI).toFloat() * 110f).toInt().coerceIn(0, 110)
        if (rimA > 4) {
            beamPaint.style = Paint.Style.STROKE
            beamPaint.strokeWidth = 6f
            beamPaint.color = Color.argb(rimA, 195, 232, 255)
            canvas.drawCircle(cx, cy, r * 0.96f, beamPaint)
            beamPaint.style = Paint.Style.FILL
        }
    }

    private fun drawShutter(canvas: Canvas, w: Float, h: Float, amount: Float) {
        maskPaint.color = Color.BLACK
        val openHalf = (h * 0.5f * amount * amount).coerceAtLeast(0f)
        val cy = h * 0.5f
        canvas.drawRect(0f, 0f, w, cy - openHalf, maskPaint)
        canvas.drawRect(0f, cy + openHalf, w, h, maskPaint)
        val edgeA = (sin(amount * PI).toFloat() * 95f).toInt().coerceIn(0, 95)
        if (edgeA > 4) {
            beamPaint.color = Color.argb(edgeA, 210, 235, 255)
            canvas.drawRect(0f, cy - openHalf - 2f, w, cy - openHalf + 2f, beamPaint)
            canvas.drawRect(0f, cy + openHalf - 2f, w, cy + openHalf + 2f, beamPaint)
        }
    }

    private fun drawCrt(
        canvas: Canvas,
        w: Float,
        h: Float,
        amount: Float,
        horizontal: Boolean,
    ) {
        maskPaint.color = Color.BLACK
        val cx = w * 0.5f
        val cy = h * 0.5f
        if (amount > 0.28f) {
            // Phase 1: collapse perpendicular axis into a bright glowing scanline
            val t = ((amount - 0.28f) / 0.72f).coerceIn(0f, 1f)
            if (horizontal) {
                val openHalfH = (h * 0.5f * t).coerceAtLeast(3f)
                canvas.drawRect(0f, 0f, w, cy - openHalfH, maskPaint)
                canvas.drawRect(0f, cy + openHalfH, w, h, maskPaint)
                val glowAlpha = ((1f - t) * 210f).toInt().coerceIn(0, 210)
                beamPaint.color = Color.argb(glowAlpha, 235, 245, 255)
                canvas.drawRect(0f, cy - 3f, w, cy + 3f, beamPaint)
            } else {
                val openHalfW = (w * 0.5f * t).coerceAtLeast(3f)
                canvas.drawRect(0f, 0f, cx - openHalfW, h, maskPaint)
                canvas.drawRect(cx + openHalfW, 0f, w, h, maskPaint)
                val glowAlpha = ((1f - t) * 210f).toInt().coerceIn(0, 210)
                beamPaint.color = Color.argb(glowAlpha, 235, 245, 255)
                canvas.drawRect(cx - 3f, 0f, cx + 3f, h, beamPaint)
            }
        } else {
            // Phase 2: shrink glowing phosphor line horizontally/vertically to a crisp center dot
            canvas.drawColor(Color.BLACK)
            val t = (amount / 0.28f).coerceIn(0f, 1f)
            val alpha = (t * 255f).toInt().coerceIn(0, 255)
            beamPaint.color = Color.argb(alpha, 240, 248, 255)
            if (horizontal) {
                val halfW = (w * 0.5f * t).coerceAtLeast(6f)
                val halfH = (5f * t).coerceAtLeast(2.5f)
                canvas.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, halfH, halfH, beamPaint)
            } else {
                val halfH = (h * 0.5f * t).coerceAtLeast(6f)
                val halfW = (5f * t).coerceAtLeast(2.5f)
                canvas.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, halfW, halfW, beamPaint)
            }
        }
    }

    private fun drawScaleAperture(canvas: Canvas, w: Float, h: Float, amount: Float) {
        maskPaint.color = Color.BLACK
        val cx = w * 0.5f
        val cy = h * 0.5f
        val hw = w * 0.5f * amount
        val hh = h * 0.5f * amount
        canvas.drawRect(0f, 0f, w, cy - hh, maskPaint)
        canvas.drawRect(0f, cy + hh, w, h, maskPaint)
        canvas.drawRect(0f, cy - hh, cx - hw, cy + hh, maskPaint)
        canvas.drawRect(cx + hw, cy - hh, w, cy + hh, maskPaint)
    }

    private fun drawWakeBloom(
        canvas: Canvas,
        w: Float,
        h: Float,
        amount: Float,
        originX: Float,
        originY: Float,
    ) {
        val maxR = kotlin.math.hypot(w.toDouble(), h.toDouble()).toFloat()
        val r = (maxR * amount).coerceAtLeast(1f)
        val edgeAlpha = ((1f - amount) * 255f).toInt().coerceIn(0, 255)
        gradientMatrix.setScale(r, r)
        gradientMatrix.postTranslate(originX, originY)
        wakeBloomGradient.setLocalMatrix(gradientMatrix)
        glowPaint.alpha = edgeAlpha
        glowPaint.shader = wakeBloomGradient
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        glowPaint.alpha = 255
    }
}

/**
 * Pure-Canvas custom UDFPS interior biometric glyph, custom uploaded PNG icon, and 120 Hz
 * recognizing animation overlay inside [DeviceEntryIconView] and [KeyguardPreviewRenderer].
 * Strictly `GONE` with 0 animators and 0 draws when `udfps.icon == "aosp" && animation == "none"`.
 */
class YasUdfpsOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var config = YasUdfpsConfig.DEFAULT
    private var phase = 0f
    private var recognizing = false
    private var releaseEnergy = 0f
    private var previewLoop = false
    private var fingerprintActive = true
    private var aodMode = false
    /** False while the host window is not on screen. A hidden preview must not schedule frames. */
    private var windowVisible = false
    private var loadedUri: String = ""
    @Volatile private var customBitmap: Bitmap? = null

    /** Optional per-component ARGB tint from Lock Screen Studio (`0` = default palette). */
    var customColorOverride: Int = 0
        set(value) {
            if (field == value) return
            field = value
            syncVisibility()
            invalidate()
        }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipPath = Path()
    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
    private val glowStrokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shaderMatrix = Matrix()
    private val hexPath = Path()
    private val ribbonPath = Path()
    private val flarePath = Path()
    private val arcRect = RectF()
    private val hsvBuf = FloatArray(3)
    // Yasvara: Cached shaders & scratch arrays to avoid per-frame allocations at 120 Hz.
    private val auroraHaloColors = IntArray(4)
    private val auroraSweepColors = IntArray(5)
    private var cachedSweepGradient: SweepGradient? = null
    private var cachedSweepCx = Float.NaN
    private var cachedSweepCy = Float.NaN
    private var cachedSweepC1 = 0
    private var cachedSweepC2 = 0
    private var cachedSweepC3 = 0
    private var cachedHaloGradient: RadialGradient? = null
    private var cachedHaloC1 = 0
    private var cachedHaloC2 = 0
    private val haloMatrix = Matrix()

    private val animator =
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

    private val releaseAnimator =
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 380L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                releaseEnergy = it.animatedValue as Float
                invalidate()
            }
            addListener(
                object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        syncAnimator()
                    }
                }
            )
        }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch {
                    YasSystemEffectsPolicy.udfps.collect { cfg ->
                        config = cfg
                        if (cfg.icon == "custom_image" && cfg.customUri.isNotBlank()) {
                            loadCustomBitmapAsync(cfg.customUri)
                        } else {
                            loadedUri = ""
                            customBitmap = null
                        }
                        syncVisibility()
                        syncAnimator()
                        invalidate()
                    }
                }
                launch {
                    // Direct real-hardware UdfpsController finger-down trigger (works on Lock Screen AND AOD!)
                    YasSystemEffectsPolicy.udfpsFingerDown.collect { down ->
                        if (!previewLoop) {
                            setRecognizing(down)
                        }
                    }
                }
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        windowVisible = windowVisibility == VISIBLE
        var p = parent as? ViewGroup
        var depth = 0
        while (p != null && depth < 2) {
            p.clipChildren = false
            p.clipToPadding = false
            p = p.parent as? ViewGroup
            depth++
        }
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        if (!windowVisible) {
            // Abort the fade. Leaving releaseEnergy high would restart the infinite animator.
            releaseAnimator.cancel()
            if (!recognizing && !previewLoop) releaseEnergy = 0f
        }
        syncAnimator()
    }

    fun setFingerprintState(isFingerprint: Boolean, isAod: Boolean) {
        if (fingerprintActive == isFingerprint && aodMode == isAod) return
        fingerprintActive = isFingerprint
        aodMode = isAod
        syncVisibility()
        syncAnimator()
        invalidate()
    }

    private fun effectiveCustomActive(): Boolean = config.isCustomActive || customColorOverride != 0

    private fun syncVisibility() {
        visibility = if (fingerprintActive && effectiveCustomActive()) VISIBLE else GONE
    }

    private fun loadCustomBitmapAsync(uriStr: String) {
        if (uriStr == loadedUri && customBitmap != null) return
        loadedUri = uriStr
        Thread {
            val bmp =
                runCatching {
                    val uri = Uri.parse(uriStr)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, bounds)
                    }
                    var sample = 1
                    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                    while (maxDim > 0 && maxDim / sample > 512) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, opts)
                    }
                }.onFailure { Log.w("YasUdfps", "Custom icon load failed: $uriStr", it) }.getOrNull()
            post {
                if (loadedUri == uriStr) {
                    val prev = customBitmap
                    customBitmap = bmp
                    invalidate()
                    if (prev != null && prev !== bmp && !prev.isRecycled) {
                        prev.recycle()
                    }
                } else if (bmp != null && !bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }.start()
    }

    fun setRecognizing(active: Boolean) {
        if (recognizing == active) return
        recognizing = active
        if (active) {
            releaseAnimator.cancel()
            releaseEnergy = 1f
        } else if (config.animation != "none" && isAttachedToWindow) {
            releaseAnimator.cancel()
            releaseAnimator.setFloatValues(releaseEnergy.coerceAtLeast(0.25f), 0f)
            releaseAnimator.start()
        } else {
            releaseEnergy = 0f
        }
        syncAnimator()
        invalidate()
    }

    /** Continuously animates recognizing effects inside KeyguardPreviewRenderer live studio. */
    fun setPreviewLoop(enabled: Boolean) {
        if (previewLoop == enabled) return
        previewLoop = enabled
        if (enabled) releaseEnergy = 1f
        syncAnimator()
        invalidate()
    }

    private fun syncAnimator() {
        val shouldRun =
            windowVisible &&
                fingerprintActive &&
                config.animation != "none" &&
                (recognizing || previewLoop || releaseEnergy > 0.01f) &&
                isAttachedToWindow
        if (shouldRun && !animator.isRunning) {
            animator.start()
        } else if (!shouldRun && animator.isRunning) {
            animator.cancel()
            phase = 0f
        }
    }

    override fun onDetachedFromWindow() {
        windowVisible = false
        releaseAnimator.cancel()
        if (!recognizing && !previewLoop) releaseEnergy = 0f
        animator.cancel()
        super.onDetachedFromWindow()
    }

    private fun resolvePalette(defaultPrimary: Int, defaultSecondary: Int): Pair<Int, Int> {
        val override = if (customColorOverride != 0) customColorOverride else config.color
        if (override == 0) return defaultPrimary to defaultSecondary
        Color.colorToHSV(override, hsvBuf)
        hsvBuf[0] = (hsvBuf[0] + 42f) % 360f
        hsvBuf[1] = (hsvBuf[1] * 0.85f).coerceIn(0.35f, 1f)
        hsvBuf[2] = (hsvBuf[2] * 1.08f).coerceIn(0.75f, 1f)
        return override to Color.HSVToColor(255, hsvBuf)
    }

    private fun argbWithAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    override fun onDraw(canvas: Canvas) {
        if (!fingerprintActive || !effectiveCustomActive()) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val density = resources.displayMetrics.density
        // Derive icon radius from parent sensor container so icon hugs hardware sensor 1:1
        // while GPU unlock bloom expands freely across the entire 240dp unclipped canvas!
        val parentMin = (parent as? View)?.let { min(it.width, it.height).toFloat() } ?: 0f
        val r =
            if (parentMin > 16f * density && parentMin < min(width, height) * 0.75f) {
                parentMin * 0.45f
            } else {
                min(min(width, height) * 0.45f, 34f * density)
            }
        val maxBloomR = min(width, height) * 0.48f
        val aodAlpha = if (aodMode) 220 else 255
        val customIconTint = if (customColorOverride != 0) customColorOverride else config.color

        // 1. Flagship GPU Biometric Unlock Animation (painted BEHIND icon with full volumetric bloom!)
        val activeEnergy = if (recognizing || previewLoop) 1f else releaseEnergy
        if (activeEnergy > 0.01f && config.animation != "none") {
            drawFlagshipAnimation(canvas, cx, cy, r, maxBloomR, density, activeEnergy)
        } else if (!recognizing && !previewLoop && releaseEnergy <= 0.01f && animator.isRunning) {
            animator.cancel()
        }

        // 2. Crisp Interior Biometric Artwork OR User-Uploaded Custom Icon
        when (config.icon) {
            "prism_ridges" -> {
                val base = if (customIconTint != 0) customIconTint else Color.WHITE
                strokePaint.strokeWidth = 2.0f * density
                strokePaint.color = argbWithAlpha(base, aodAlpha)
                canvas.drawCircle(cx, cy, r * 0.96f, strokePaint)
                strokePaint.strokeWidth = 1.2f * density
                strokePaint.color = argbWithAlpha(base, (aodAlpha * 0.52f).toInt())
                canvas.drawCircle(cx, cy, r * 0.80f, strokePaint)
                strokePaint.strokeWidth = 1.85f * density
                strokePaint.color = argbWithAlpha(base, aodAlpha)
                for (i in PRISM_SCALES.indices) {
                    val ri = r * PRISM_SCALES[i]
                    arcRect.set(cx - ri, cy - ri, cx + ri, cy + ri)
                    canvas.drawArc(arcRect, PRISM_STARTS[i], PRISM_SWEEPS[i], false, strokePaint)
                    canvas.drawArc(arcRect, PRISM_STARTS[i] + 180f, PRISM_SWEEPS[i] * 0.86f, false, strokePaint)
                }
                fillPaint.color = argbWithAlpha(base, aodAlpha)
                canvas.drawCircle(cx, cy, r * 0.085f, fillPaint)
            }
            "emerald_swirl" -> {
                val green =
                    if (customIconTint != 0) argbWithAlpha(customIconTint, aodAlpha)
                    else if (aodMode) Color.argb(225, 167, 243, 208)
                    else Color.rgb(52, 211, 153)
                strokePaint.strokeWidth = 2.4f * density
                strokePaint.color = green
                arcRect.set(cx - r * 0.94f, cy - r * 0.94f, cx + r * 0.94f, cy + r * 0.94f)
                canvas.drawArc(arcRect, -55f, 125f, false, strokePaint)
                canvas.drawArc(arcRect, 125f, 125f, false, strokePaint)
                strokePaint.strokeWidth = 1.9f * density
                for (i in 0 until 3) {
                    val ri = r * (0.62f - i * 0.18f)
                    arcRect.set(cx - ri, cy - ri, cx + ri, cy + ri)
                    val baseAng = i * 48f
                    canvas.drawArc(arcRect, baseAng, 145f, false, strokePaint)
                    strokePaint.color = argbWithAlpha(green, 180)
                    canvas.drawArc(arcRect, baseAng + 180f, 130f, false, strokePaint)
                    strokePaint.color = green
                }
                fillPaint.color = green
                canvas.drawCircle(cx, cy, r * 0.09f, fillPaint)
            }
            "dot_matrix" -> {
                val (cyan, violet) =
                    resolvePalette(
                        defaultPrimary = if (aodMode) Color.rgb(224, 242, 254) else Color.rgb(56, 189, 248),
                        defaultSecondary = if (aodMode) Color.rgb(243, 232, 255) else Color.rgb(232, 121, 249),
                    )
                for (ring in DOT_RING_COUNTS.indices) {
                    fillPaint.color = argbWithAlpha(if (ring % 2 == 0) cyan else violet, aodAlpha)
                    val rr = r * DOT_RING_RADII[ring]
                    val dr = r * DOT_SIZES[ring]
                    val count = DOT_RING_COUNTS[ring]
                    for (i in 0 until count) {
                        val ang = (i * (360.0 / count) - 90.0) * PI / 180.0
                        canvas.drawCircle(
                            cx + (rr * cos(ang)).toFloat(),
                            cy + (rr * sin(ang)).toFloat(),
                            dr,
                            fillPaint,
                        )
                    }
                }
                fillPaint.color = Color.argb(aodAlpha, 255, 255, 255)
                canvas.drawCircle(cx, cy, r * 0.085f, fillPaint)
            }
            "circuit_hex" -> {
                val mint =
                    if (customIconTint != 0) argbWithAlpha(customIconTint, aodAlpha)
                    else if (aodMode) Color.argb(220, 167, 243, 208)
                    else Color.rgb(80, 255, 190)
                for (sIdx in HEX_SCALES.indices) {
                    hexPath.reset()
                    val hr = r * HEX_SCALES[sIdx]
                    for (i in 0 until 6) {
                        val ang = (i * 60.0 - 30.0) * PI / 180.0
                        val px = cx + (hr * cos(ang)).toFloat()
                        val py = cy + (hr * sin(ang)).toFloat()
                        if (i == 0) hexPath.moveTo(px, py) else hexPath.lineTo(px, py)
                    }
                    hexPath.close()
                    strokePaint.strokeWidth = HEX_WIDTHS[sIdx] * density
                    strokePaint.color = if (sIdx == 1) argbWithAlpha(mint, 175) else mint
                    canvas.drawPath(hexPath, strokePaint)
                }
                fillPaint.color = mint
                canvas.drawCircle(cx, cy, r * 0.09f, fillPaint)
            }
            "minimal_core" -> {
                val base = if (customIconTint != 0) customIconTint else Color.WHITE
                strokePaint.strokeWidth = 1.4f * density
                strokePaint.color = argbWithAlpha(base, (aodAlpha * 0.65f).toInt())
                canvas.drawCircle(cx, cy, r * 0.90f, strokePaint)
                strokePaint.strokeWidth = 1.9f * density
                strokePaint.color = argbWithAlpha(base, aodAlpha)
                arcRect.set(cx - r * 0.48f, cy - r * 0.48f, cx + r * 0.48f, cy + r * 0.48f)
                canvas.drawArc(arcRect, -135f, 95f, false, strokePaint)
                canvas.drawArc(arcRect, 45f, 95f, false, strokePaint)
                fillPaint.color = argbWithAlpha(base, aodAlpha)
                canvas.drawCircle(cx, cy, r * 0.11f, fillPaint)
            }
            "star_lens" -> {
                val (accentCol, _) = resolvePalette(Color.rgb(125, 211, 252), Color.WHITE)
                strokePaint.strokeWidth = 1.7f * density
                strokePaint.color = argbWithAlpha(accentCol, aodAlpha)
                canvas.drawCircle(cx, cy, r * 0.88f, strokePaint)
                hexPath.reset()
                val outer = r * 0.64f
                val inner = r * 0.18f
                for (i in 0 until 8) {
                    val rr = if (i % 2 == 0) outer else inner
                    val ang = (i * 45.0 - 90.0) * PI / 180.0
                    val px = cx + (rr * cos(ang)).toFloat()
                    val py = cy + (rr * sin(ang)).toFloat()
                    if (i == 0) hexPath.moveTo(px, py) else hexPath.lineTo(px, py)
                }
                hexPath.close()
                fillPaint.color = argbWithAlpha(if (customIconTint != 0) customIconTint else Color.WHITE, aodAlpha)
                canvas.drawPath(hexPath, fillPaint)
            }
            "custom_image" -> {
                val bmp = customBitmap
                if (bmp != null && !bmp.isRecycled) {
                    val iconR = r * 0.88f
                    canvas.save()
                    clipPath.reset()
                    clipPath.addCircle(cx, cy, iconR, Path.Direction.CW)
                    canvas.clipPath(clipPath)
                    bitmapPaint.alpha = aodAlpha
                    arcRect.set(cx - iconR, cy - iconR, cx + iconR, cy + iconR)
                    canvas.drawBitmap(bmp, null, arcRect, bitmapPaint)
                    canvas.restore()
                } else {
                    strokePaint.strokeWidth = 1.6f * density
                    strokePaint.color = Color.argb(180, 255, 255, 255)
                    canvas.drawCircle(cx, cy, r * 0.72f, strokePaint)
                }
            }
        }
    }

    private fun drawFlagshipAnimation(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        maxBloomR: Float,
        density: Float,
        energy: Float,
    ) {
        val reach = min(maxBloomR, r * 3.15f)
        val p = phase
        val breathe = 0.5f + 0.5f * sin(p * 2.0 * PI).toFloat()

        when (config.animation) {
            "aurora_bloom" -> {
                val (c1, c2) = resolvePalette(Color.rgb(56, 189, 248), Color.rgb(192, 132, 252))
                val c3 = Color.rgb(52, 211, 153)
                // 1. Volumetric radial bloom halo (cached unit gradient + scale/translate matrix)
                val haloR = (r * (1.85f + 0.55f * breathe)).coerceAtMost(reach).coerceAtLeast(1f)
                var haloGrad = cachedHaloGradient
                if (haloGrad == null || cachedHaloC1 != c1 || cachedHaloC2 != c2) {
                    auroraHaloColors[0] = argbWithAlpha(Color.WHITE, 130)
                    auroraHaloColors[1] = argbWithAlpha(c1, 145)
                    auroraHaloColors[2] = argbWithAlpha(c2, 72)
                    auroraHaloColors[3] = Color.TRANSPARENT
                    haloGrad = RadialGradient(0f, 0f, 1f, auroraHaloColors, AURORA_HALO_STOPS, Shader.TileMode.CLAMP)
                    cachedHaloGradient = haloGrad
                    cachedHaloC1 = c1
                    cachedHaloC2 = c2
                }
                haloMatrix.setScale(haloR, haloR)
                haloMatrix.postTranslate(cx, cy)
                haloGrad.setLocalMatrix(haloMatrix)
                shaderPaint.style = Paint.Style.FILL
                shaderPaint.alpha = (255f * energy).toInt().coerceIn(0, 255)
                shaderPaint.shader = haloGrad
                canvas.drawCircle(cx, cy, haloR, shaderPaint)

                // 2. Rotating prismatic SweepGradient plasma ring (cached per center/palette)
                val ringR = (r * (1.18f + 0.16f * breathe)).coerceAtMost(reach * 0.85f)
                var sweep = cachedSweepGradient
                if (sweep == null || cachedSweepCx != cx || cachedSweepCy != cy ||
                    cachedSweepC1 != c1 || cachedSweepC2 != c2 || cachedSweepC3 != c3
                ) {
                    auroraSweepColors[0] = c1
                    auroraSweepColors[1] = c2
                    auroraSweepColors[2] = Color.WHITE
                    auroraSweepColors[3] = c3
                    auroraSweepColors[4] = c1
                    sweep = SweepGradient(cx, cy, auroraSweepColors, AURORA_SWEEP_STOPS)
                    cachedSweepGradient = sweep
                    cachedSweepCx = cx
                    cachedSweepCy = cy
                    cachedSweepC1 = c1
                    cachedSweepC2 = c2
                    cachedSweepC3 = c3
                }
                shaderMatrix.setRotate(p * 360f, cx, cy)
                sweep.setLocalMatrix(shaderMatrix)
                shaderPaint.style = Paint.Style.STROKE
                shaderPaint.shader = sweep
                shaderPaint.strokeWidth = 9.5f * density
                shaderPaint.alpha = (115 * energy).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, ringR, shaderPaint)
                shaderPaint.strokeWidth = 2.6f * density
                shaderPaint.alpha = (245 * energy).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, ringR, shaderPaint)
                shaderPaint.shader = null

                // 3. Expanding outer shockwave + 24 sparkling orbital stardust particles
                val waveR = r * 1.05f + (reach - r * 1.05f) * p
                val waveA = ((1f - p) * (1f - p) * 210f * energy).toInt()
                glowStrokePaint.strokeWidth = 5.5f * density
                glowStrokePaint.color = argbWithAlpha(c2, waveA / 2)
                canvas.drawCircle(cx, cy, waveR, glowStrokePaint)
                strokePaint.strokeWidth = 1.6f * density
                strokePaint.color = argbWithAlpha(Color.WHITE, waveA)
                canvas.drawCircle(cx, cy, waveR, strokePaint)

                for (i in 0 until 24) {
                    val u = (p + i / 24f) % 1f
                    val ease = 1f - (1f - u) * (1f - u)
                    val pr = r * 0.96f + (reach - r * 0.96f) * ease
                    val ang = (i * 137.508 + p * 65.0) * PI / 180.0
                    val pa = (sin(u * PI).toFloat() * 245f * energy).toInt()
                    val dotR = (2.6f - u * 1.5f).coerceAtLeast(0.8f) * density
                    val col = when (i % 3) {
                        0 -> Color.WHITE
                        1 -> c1
                        else -> c2
                    }
                    fillPaint.color = argbWithAlpha(col, pa / 3)
                    canvas.drawCircle(cx + (pr * cos(ang)).toFloat(), cy + (pr * sin(ang)).toFloat(), dotR * 2.4f, fillPaint)
                    fillPaint.color = argbWithAlpha(col, pa)
                    canvas.drawCircle(cx + (pr * cos(ang)).toFloat(), cy + (pr * sin(ang)).toFloat(), dotR, fillPaint)
                }
            }

            "starlight_burst" -> {
                val (c1, c2) = resolvePalette(Color.rgb(253, 224, 71), Color.rgb(125, 211, 252))
                // 1. Blazing radial star core
                val coreR = (r * (2.05f + 0.35f * breathe)).coerceAtMost(reach)
                shaderPaint.style = Paint.Style.FILL
                shaderPaint.shader = RadialGradient(
                    cx, cy, coreR,
                    intArrayOf(
                        argbWithAlpha(Color.WHITE, (180 * energy).toInt()),
                        argbWithAlpha(c1, (140 * energy).toInt()),
                        argbWithAlpha(c2, (60 * energy).toInt()),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.28f, 0.62f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(cx, cy, coreR, shaderPaint)
                shaderPaint.shader = null

                // 2. 16 tapered volumetric diamond starlight rays radiating outward
                for (i in 0 until 16) {
                    val isMajor = i % 2 == 0
                    val rayPhase = (p + if (isMajor) 0f else 0.25f) % 1f
                    val ease = 1f - (1f - rayPhase) * (1f - rayPhase)
                    val innerR = r * (0.78f + 0.20f * ease)
                    val outerR = (r * (if (isMajor) 1.55f else 1.25f) + (reach - r * 1.25f) * ease).coerceAtMost(reach)
                    val ang = (i * 22.5 + p * 18.0) * PI / 180.0
                    val ca = cos(ang).toFloat()
                    val sa = sin(ang).toFloat()
                    val px = -sa
                    val py = ca
                    val halfW = (if (isMajor) 3.4f else 2.0f) * density * (1f - rayPhase * 0.45f)
                    val midR = innerR + (outerR - innerR) * 0.28f
                    flarePath.reset()
                    flarePath.moveTo(cx + innerR * ca, cy + innerR * sa)
                    flarePath.lineTo(cx + midR * ca + px * halfW, cy + midR * sa + py * halfW)
                    flarePath.lineTo(cx + outerR * ca, cy + outerR * sa)
                    flarePath.lineTo(cx + midR * ca - px * halfW, cy + midR * sa - py * halfW)
                    flarePath.close()
                    val rayA = (sin(rayPhase * PI).toFloat() * (if (isMajor) 235f else 175f) * energy).toInt()
                    fillPaint.color = argbWithAlpha(if (isMajor) c1 else c2, rayA)
                    canvas.drawPath(flarePath, fillPaint)
                    fillPaint.color = argbWithAlpha(Color.WHITE, (rayA * 0.72f).toInt())
                    canvas.drawLine(cx + innerR * ca, cy + innerR * sa, cx + outerR * 0.85f * ca, cy + outerR * 0.85f * sa, strokePaint.apply {
                        strokeWidth = 1.1f * density
                        color = argbWithAlpha(Color.WHITE, (rayA * 0.75f).toInt())
                    })
                }

                // 3. Dual shockwave rings + 20 shooting diamond sparks
                for (k in 0 until 2) {
                    val pk = (p + k * 0.5f) % 1f
                    val rk = r * 0.98f + (reach - r * 0.98f) * (1f - (1f - pk) * (1f - pk))
                    val ak = ((1f - pk) * 215f * energy).toInt()
                    glowStrokePaint.strokeWidth = 6f * density
                    glowStrokePaint.color = argbWithAlpha(if (k == 0) c1 else c2, ak / 3)
                    canvas.drawCircle(cx, cy, rk, glowStrokePaint)
                    strokePaint.strokeWidth = 1.8f * density
                    strokePaint.color = argbWithAlpha(Color.WHITE, ak)
                    canvas.drawCircle(cx, cy, rk, strokePaint)
                }
                for (i in 0 until 20) {
                    val u = (p * 1.4f + i / 20f) % 1f
                    val pr = r * 1.0f + (reach - r * 0.9f) * u
                    val ang = (i * 18.0 + sin(i.toDouble()) * 14.0) * PI / 180.0
                    val sa = ((1f - u) * 245f * energy).toInt()
                    val sr = (2.4f * (1f - u * 0.5f)) * density
                    fillPaint.color = argbWithAlpha(if (i % 2 == 0) Color.WHITE else c1, sa)
                    canvas.drawCircle(cx + (pr * cos(ang)).toFloat(), cy + (pr * sin(ang)).toFloat(), sr, fillPaint)
                }
            }

            "neon_vortex" -> {
                val (c1, c2) = resolvePalette(Color.rgb(56, 189, 248), Color.rgb(232, 121, 249))
                // 1. Electric core glow
                val glowR = (r * (2.15f + 0.30f * breathe)).coerceAtMost(reach)
                shaderPaint.style = Paint.Style.FILL
                shaderPaint.shader = RadialGradient(
                    cx, cy, glowR,
                    intArrayOf(
                        argbWithAlpha(Color.WHITE, (135 * energy).toInt()),
                        argbWithAlpha(c1, (135 * energy).toInt()),
                        argbWithAlpha(c2, (65 * energy).toInt()),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.30f, 0.65f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(cx, cy, glowR, shaderPaint)
                shaderPaint.shader = null

                // 2. 3-arm glowing logarithmic spiral plasma ribbons
                val baseSpin = p * 2.0 * PI
                for (arm in 0 until 3) {
                    val armOffset = arm * (2.0 * PI / 3.0)
                    val col = if (arm % 2 == 0) c1 else c2
                    ribbonPath.reset()
                    val segs = 28
                    for (s in 0..segs) {
                        val u = s / segs.toFloat()
                        val sr = r * 0.92f + (reach * 0.92f - r * 0.92f) * u
                        val ang = baseSpin + armOffset + u * 2.35
                        val px = cx + (sr * cos(ang)).toFloat()
                        val py = cy + (sr * sin(ang)).toFloat()
                        if (s == 0) ribbonPath.moveTo(px, py) else ribbonPath.lineTo(px, py)
                    }
                    glowStrokePaint.strokeWidth = 9.0f * density
                    glowStrokePaint.color = argbWithAlpha(col, (85 * energy).toInt())
                    canvas.drawPath(ribbonPath, glowStrokePaint)
                    strokePaint.strokeWidth = 2.6f * density
                    strokePaint.color = argbWithAlpha(col, (220 * energy).toInt())
                    canvas.drawPath(ribbonPath, strokePaint)
                    strokePaint.strokeWidth = 1.1f * density
                    strokePaint.color = argbWithAlpha(Color.WHITE, (200 * energy).toInt())
                    canvas.drawPath(ribbonPath, strokePaint)
                }

                // 3. Swirling luminous orbital sparks
                for (i in 0 until 18) {
                    val u = (p + i / 18f) % 1f
                    val sr = r * 1.05f + (reach * 0.88f - r * 1.05f) * u
                    val ang = baseSpin * 1.3 + i * 0.9 + u * 2.0
                    val a = (sin(u * PI).toFloat() * 240f * energy).toInt()
                    fillPaint.color = argbWithAlpha(if (i % 2 == 0) Color.WHITE else c2, a)
                    canvas.drawCircle(cx + (sr * cos(ang)).toFloat(), cy + (sr * sin(ang)).toFloat(), 2.2f * density, fillPaint)
                }
            }

            "liquid_ripple" -> {
                val (c1, c2) = resolvePalette(Color.rgb(186, 230, 253), Color.rgb(216, 180, 254))
                // 1. Soft liquid glass ambient pool
                val poolR = (r * 2.2f).coerceAtMost(reach)
                shaderPaint.style = Paint.Style.FILL
                shaderPaint.shader = RadialGradient(
                    cx, cy, poolR,
                    intArrayOf(
                        argbWithAlpha(c1, (95 * energy).toInt()),
                        argbWithAlpha(c2, (48 * energy).toInt()),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(cx, cy, poolR, shaderPaint)
                shaderPaint.shader = null

                // 2. 4 phase-offset translucent glass refraction ripples with chromatic fringe & specular crescent
                for (k in 0 until 4) {
                    val pk = (p + k * 0.25f) % 1f
                    val ease = 1f - (1f - pk) * (1f - pk)
                    val rk = r * 0.94f + (reach - r * 0.94f) * ease
                    val fade = sin(pk * PI).toFloat() * (1f - pk * 0.35f) * energy
                    val alpha = (230f * fade).toInt()
                    // Chromatic cyan/magenta dispersion halo
                    glowStrokePaint.strokeWidth = (7.5f - pk * 3.5f) * density
                    glowStrokePaint.color = argbWithAlpha(c1, (alpha * 0.42f).toInt())
                    canvas.drawCircle(cx - 1.2f * density, cy - 1.2f * density, rk, glowStrokePaint)
                    glowStrokePaint.color = argbWithAlpha(c2, (alpha * 0.34f).toInt())
                    canvas.drawCircle(cx + 1.2f * density, cy + 1.2f * density, rk, glowStrokePaint)
                    // Primary liquid rim
                    strokePaint.strokeWidth = (2.4f - pk * 1.1f).coerceAtLeast(0.9f) * density
                    strokePaint.color = argbWithAlpha(Color.WHITE, (alpha * 0.85f).toInt())
                    canvas.drawCircle(cx, cy, rk, strokePaint)
                    // Top-left specular highlight crescent
                    arcRect.set(cx - rk, cy - rk, cx + rk, cy + rk)
                    strokePaint.strokeWidth = (3.4f - pk * 1.4f).coerceAtLeast(1.2f) * density
                    strokePaint.color = argbWithAlpha(Color.WHITE, alpha)
                    canvas.drawArc(arcRect, -150f + k * 14f, 68f, false, strokePaint)
                }
            }

            "cyber_hex" -> {
                val (c1, c2) = resolvePalette(Color.rgb(52, 211, 153), Color.rgb(56, 189, 248))
                // 1. Rotating SweepGradient holographic radar cone
                val coneR = (r * 2.55f).coerceAtMost(reach)
                val sweep = SweepGradient(
                    cx, cy,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.TRANSPARENT,
                        argbWithAlpha(c2, (75 * energy).toInt()),
                        argbWithAlpha(c1, (185 * energy).toInt()),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.58f, 0.80f, 0.98f, 1f),
                )
                shaderMatrix.setRotate(p * 360f, cx, cy)
                sweep.setLocalMatrix(shaderMatrix)
                shaderPaint.style = Paint.Style.FILL
                shaderPaint.shader = sweep
                canvas.drawCircle(cx, cy, coneR, shaderPaint)
                shaderPaint.shader = null

                // 2. 3 expanding glowing holographic hexagon meshes + blazing vertex nodes
                for (k in 0 until 3) {
                    val pk = (p + k * 0.333f) % 1f
                    val hr = r * 0.96f + (reach * 0.95f - r * 0.96f) * pk
                    val ha = ((1f - pk) * 235f * energy).toInt()
                    hexPath.reset()
                    val rotDeg = -30.0 + pk * 24.0
                    for (i in 0 until 6) {
                        val ang = (i * 60.0 + rotDeg) * PI / 180.0
                        val vx = cx + (hr * cos(ang)).toFloat()
                        val vy = cy + (hr * sin(ang)).toFloat()
                        if (i == 0) hexPath.moveTo(vx, vy) else hexPath.lineTo(vx, vy)
                        // Vertex flare node
                        fillPaint.color = argbWithAlpha(Color.WHITE, ha)
                        canvas.drawCircle(vx, vy, 2.2f * density, fillPaint)
                    }
                    hexPath.close()
                    glowStrokePaint.strokeWidth = 6.5f * density
                    glowStrokePaint.color = argbWithAlpha(if (k % 2 == 0) c1 else c2, ha / 3)
                    canvas.drawPath(hexPath, glowStrokePaint)
                    strokePaint.strokeWidth = 1.8f * density
                    strokePaint.color = argbWithAlpha(if (k % 2 == 0) c1 else Color.WHITE, ha)
                    canvas.drawPath(hexPath, strokePaint)
                }
            }

            else -> { // "cosmos_nebula"
                val (c1, c2) = resolvePalette(Color.rgb(99, 102, 241), Color.rgb(244, 114, 182))
                // 1. Deep multi-stop radial nebula cloud
                val nebR = (r * (2.55f + 0.35f * breathe)).coerceAtMost(reach)
                shaderPaint.style = Paint.Style.FILL
                shaderPaint.shader = RadialGradient(
                    cx, cy, nebR,
                    intArrayOf(
                        argbWithAlpha(Color.WHITE, (145 * energy).toInt()),
                        argbWithAlpha(c2, (150 * energy).toInt()),
                        argbWithAlpha(c1, (95 * energy).toInt()),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.26f, 0.58f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(cx, cy, nebR, shaderPaint)
                shaderPaint.shader = null

                // 2. Dual counter-rotating orbital plasma wisps
                for (ring in 0 until 2) {
                    val rr = (r * (1.35f + ring * 0.48f)).coerceAtMost(reach * 0.9f)
                    arcRect.set(cx - rr, cy - rr, cx + rr, cy + rr)
                    val startDeg = if (ring == 0) p * 360f else -p * 270f + 60f
                    val col = if (ring == 0) c1 else c2
                    glowStrokePaint.strokeWidth = 8.0f * density
                    glowStrokePaint.color = argbWithAlpha(col, (95 * energy).toInt())
                    canvas.drawArc(arcRect, startDeg, 130f, false, glowStrokePaint)
                    canvas.drawArc(arcRect, startDeg + 180f, 110f, false, glowStrokePaint)
                    strokePaint.strokeWidth = 2.1f * density
                    strokePaint.color = argbWithAlpha(Color.WHITE, (215 * energy).toInt())
                    canvas.drawArc(arcRect, startDeg, 130f, false, strokePaint)
                    canvas.drawArc(arcRect, startDeg + 180f, 110f, false, strokePaint)
                }

                // 3. 28 twinkling cosmic starfield particles
                for (i in 0 until 28) {
                    val u = (p + i / 28f) % 1f
                    val sr = r * 1.0f + (reach * 0.96f - r * 1.0f) * ((i * 37 % 100) / 100f)
                    val ang = (i * 137.5 + p * (if (i % 2 == 0) 40.0 else -28.0)) * PI / 180.0
                    val twinkle = (0.35f + 0.65f * sin((u * 2f * PI)).toFloat().let { if (it < 0f) -it else it })
                    val a = (245f * twinkle * energy).toInt()
                    val dotR = (if (i % 4 == 0) 2.6f else 1.5f) * density
                    fillPaint.color = argbWithAlpha(if (i % 3 == 0) Color.WHITE else if (i % 3 == 1) c1 else c2, a)
                    canvas.drawCircle(cx + (sr * cos(ang)).toFloat(), cy + (sr * sin(ang)).toFloat(), dotR, fillPaint)
                }
            }
        }
    }

    companion object {
        private val PRISM_SCALES = floatArrayOf(0.58f, 0.40f, 0.23f)
        private val PRISM_STARTS = floatArrayOf(-150f, -162f, -145f)
        private val PRISM_SWEEPS = floatArrayOf(120f, 144f, 110f)
        private val DOT_RING_COUNTS = intArrayOf(12, 8, 5)
        private val DOT_RING_RADII = floatArrayOf(0.82f, 0.54f, 0.27f)
        private val DOT_SIZES = floatArrayOf(0.068f, 0.062f, 0.056f)
        private val HEX_SCALES = floatArrayOf(0.95f, 0.64f, 0.34f)
        private val HEX_WIDTHS = floatArrayOf(2.1f, 1.7f, 1.5f)
        private val AURORA_HALO_STOPS = floatArrayOf(0f, 0.34f, 0.68f, 1f)
        private val AURORA_SWEEP_STOPS = floatArrayOf(0f, 0.28f, 0.52f, 0.76f, 1f)

        fun iconTintColor(style: String): Int? =
            when (style) {
                "prism_ridges" -> Color.WHITE
                "emerald_swirl" -> Color.rgb(52, 211, 153)
                "dot_matrix" -> Color.rgb(56, 189, 248)
                "minimal_core" -> Color.argb(215, 255, 255, 255)
                "circuit_hex" -> Color.rgb(80, 255, 190)
                "star_lens" -> Color.WHITE
                else -> null
            }
    }
}

/**
 * Lightweight zero-idle-cost AOD notification edge lighting overlay.
 * Stays [View.GONE] unless a Doze notification pulse triggers while `transitions.edgeLighting` is
 * enabled; renders a smooth rotating Material You perimeter sweep with zero per-frame allocations.
 */
class YasAodEdgeLightingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var sweepDeg = 0f
    private val rect = RectF()
    private val shaderMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var lastW = 0
    private var lastH = 0

    private val outerGlowPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f * resources.displayMetrics.density
            alpha = 95
        }

    private val corePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f * resources.displayMetrics.density
        }

    private val animator =
        ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                sweepDeg = it.animatedValue as Float
                invalidate()
            }
        }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
        repeatWhenAttached {
            lifecycleScope.launch {
                YasSystemEffectsPolicy.edgeLightingPulsing.collect { active ->
                    if (active && YasSystemEffectsPolicy.currentTransitions.edgeLighting) {
                        visibility = VISIBLE
                        if (!animator.isRunning) animator.start()
                    } else {
                        if (animator.isRunning) animator.cancel()
                        visibility = GONE
                    }
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (animator.isRunning) animator.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        if (visibility != VISIBLE || width <= 0 || height <= 0) return
        if (sweepShader == null || width != lastW || height != lastH) {
            lastW = width
            lastH = height
            val accent =
                runCatching {
                    context.getColor(android.R.color.system_accent1_200)
                }.getOrDefault(Color.rgb(120, 215, 255))
            val accent2 =
                runCatching {
                    context.getColor(android.R.color.system_accent3_200)
                }.getOrDefault(Color.rgb(210, 165, 255))
            sweepShader =
                SweepGradient(
                    width * 0.5f,
                    height * 0.5f,
                    intArrayOf(
                        Color.TRANSPARENT,
                        accent,
                        Color.WHITE,
                        accent2,
                        Color.TRANSPARENT,
                        accent,
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.16f, 0.25f, 0.34f, 0.50f, 0.75f, 1f),
                )
            outerGlowPaint.shader = sweepShader
            corePaint.shader = sweepShader
        }
        shaderMatrix.setRotate(sweepDeg, width * 0.5f, height * 0.5f)
        sweepShader?.setLocalMatrix(shaderMatrix)
        val density = resources.displayMetrics.density
        val inset = 2.5f * density
        val radius = 38f * density
        rect.set(inset, inset, width - inset, height - inset)
        canvas.drawRoundRect(rect, radius, radius, outerGlowPaint)
        canvas.drawRoundRect(rect, radius, radius, corePaint)
    }
}

/**
 * CoreStartable driving hot-reload for Sprint 5/6/7 system effects:
 * - Navbar geometry (`YasSystemEffectsPolicy.navbar`)
 * - Screen Off/On morphs & AOD edge lighting (`YasSystemEffectsPolicy.transitions`)
 * - Custom UDFPS (`YasSystemEffectsPolicy.udfps`)
 * - LiveBoot native property bridge (`persist.yasvara.liveboot`)
 * - Offline charging theme bridge (`persist.yasvara.charger.theme` -> `/metadata/yasvara_charger/theme`)
 * - Lazy System Sound Effects Suite (zero listeners / zero audio buffers when stock AOSP)
 */
@SysUISingleton
class YasSystemEffectsController
@Inject
constructor(
    private val context: Context,
    private val repository: YasThemeRepository,
    @Application private val scope: CoroutineScope,
    @Background private val bgDispatcher: CoroutineDispatcher,
) : CoreStartable {

    private var soundConfig = YasSoundSuiteConfig.DEFAULT
    private var receiverRegistered = false

    private val soundReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val cfg = soundConfig
                if (!cfg.isCustomActive) return
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON ->
                        if (cfg.wakeEnabled) playEffect(cfg, isWake = true)
                    Intent.ACTION_SCREEN_OFF ->
                        if (cfg.sleepEnabled && cfg.preset != "aosp") playEffect(cfg, isWake = false)
                    Intent.ACTION_POWER_CONNECTED ->
                        if (cfg.chargingEnabled && cfg.preset != "aosp") playEffect(cfg, isCharge = true)
                }
            }
        }

    override fun start() {
        scope.launch {
            repository.navbar.collect { YasSystemEffectsPolicy.updateNavbar(it) }
        }
        scope.launch {
            repository.transitions.collect { tr ->
                YasSystemEffectsPolicy.transitions.value = tr
                scope.launch(bgDispatcher) {
                    runCatching { SystemProperties.set("persist.yasvara.screen_off", tr.screenOff) }
                }
            }
        }
        scope.launch {
            repository.aod.collect { aodCfg ->
                YasSystemEffectsPolicy.aod.value = aodCfg
                org.yasvara.clocks.ClockFaceView.globalAodMorph = aodCfg.clockMorph
                org.yasvara.clocks.ClockFaceView.globalAodAccentColor = aodCfg.accentColor
                org.yasvara.clocks.ClockFaceView.globalAodClockFace = aodCfg.clockFace
            }
        }
        scope.launch {
            repository.udfps.collect { YasSystemEffectsPolicy.udfps.value = it }
        }
        scope.launch(bgDispatcher) {
            repository.liveBoot.collect { lb ->
                runCatching { SystemProperties.set("persist.yasvara.liveboot", lb.toPropValue()) }
            }
        }
        scope.launch(bgDispatcher) {
            repository.chargerTheme.collect { theme ->
                runCatching { SystemProperties.set("persist.yasvara.charger.theme", theme) }
            }
        }
        scope.launch {
            repository.lockChargingStyle.collect { style ->
                YasSystemEffectsPolicy.lockChargingStyle.value = style
            }
        }
        scope.launch {
            repository.sounds.collect { cfg ->
                soundConfig = cfg
                YasSystemEffectsPolicy.sounds.value = cfg
                syncSoundReceiver(cfg.isCustomActive)
            }
        }
    }

    private fun syncSoundReceiver(needed: Boolean) {
        if (needed && !receiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                }
            context.registerReceiver(soundReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        } else if (!needed && receiverRegistered) {
            try {
                context.unregisterReceiver(soundReceiver)
            } catch (_: IllegalArgumentException) {}
            receiverRegistered = false
        }
    }

    private fun playEffect(
        cfg: YasSoundSuiteConfig,
        isWake: Boolean = false,
        isCharge: Boolean = false,
    ) {
        scope.launch(bgDispatcher) {
            try {
                val audioManager = context.getSystemService(AudioManager::class.java)
                if (audioManager != null) {
                    if (audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) return@launch
                    if (audioManager.isStreamMute(audioManager.uiSoundsStreamType)) return@launch
                }
                val cr = context.contentResolver
                if (isCharge) {
                    val enabled =
                        Settings.Secure.getIntForUser(
                            cr,
                            Settings.Secure.CHARGING_SOUNDS_ENABLED,
                            1,
                            UserHandle.USER_CURRENT,
                        )
                    if (enabled == 0) return@launch
                } else if (!isWake) {
                    val enabled =
                        Settings.System.getIntForUser(
                            cr,
                            Settings.System.LOCKSCREEN_SOUNDS_ENABLED,
                            1,
                            UserHandle.USER_CURRENT,
                        )
                    if (enabled == 0) return@launch
                }
                if (isWake && cfg.customWakePath.isNotBlank()) {
                    if (tryPlayCustomClip(cfg.customWakePath)) return@launch
                }
                val tone =
                    when {
                        isCharge -> ToneGenerator.TONE_PROP_ACK
                        isWake && cfg.preset == "retro" -> ToneGenerator.TONE_PROP_BEEP2
                        isWake -> ToneGenerator.TONE_PROP_BEEP
                        else -> ToneGenerator.TONE_PROP_NACK
                    }
                val tg = ToneGenerator(AudioManager.STREAM_SYSTEM, 42)
                try {
                    tg.startTone(tone, 65)
                    android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed({ runCatching { tg.release() } }, 140L)
                } catch (t: Throwable) {
                    runCatching { tg.release() }
                    throw t
                }
            } catch (t: Throwable) {
                Log.w("YasSoundSuite", "Sound cue skipped", t)
            }
        }
    }

    private fun tryPlayCustomClip(source: String): Boolean {
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            if (source.startsWith("content://")) {
                val afd = context.contentResolver.openAssetFileDescriptor(Uri.parse(source), "r")
                    ?: run {
                        mp.release()
                        return false
                    }
                afd.use {
                    if (it.declaredLength < 0) {
                        mp.setDataSource(it.fileDescriptor)
                    } else {
                        mp.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
                    }
                }
            } else {
                val file = File(source)
                if (!file.exists() || !file.canRead()) {
                    mp.release()
                    return false
                }
                mp.setDataSource(file.absolutePath)
            }
            mp.setOnCompletionListener { it.release() }
            mp.setOnErrorListener { player, _, _ ->
                player.release()
                true
            }
            mp.prepare()
            mp.start()
            return true
        } catch (t: Throwable) {
            runCatching { mp.release() }
            Log.w("YasSoundSuite", "Custom clip playback failed", t)
            return false
        }
    }
}
