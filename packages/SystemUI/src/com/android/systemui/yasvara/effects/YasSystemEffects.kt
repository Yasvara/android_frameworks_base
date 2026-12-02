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
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.compose.runtime.Immutable
import androidx.lifecycle.lifecycleScope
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
    val pillLengthDp: Int = 108,
    val pillThicknessDp: Int = 4,
    val pillOpacity: Int = 85,
    val hideImeSpace: Boolean = false,
    val showImeArrows: Boolean = false,
) {
    val isCustomized: Boolean
        get() = pillLengthDp != 108 || pillThicknessDp != 4 || pillOpacity != 85

    companion object {
        val DEFAULT = YasNavbarConfig()

        fun parse(obj: JSONObject?): YasNavbarConfig {
            if (obj == null) return DEFAULT
            return YasNavbarConfig(
                pillLengthDp = obj.optInt("pillLengthDp", 108).coerceIn(48, 220),
                pillThicknessDp = obj.optInt("pillThicknessDp", 4).coerceIn(2, 8),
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
) {
    val isCustomActive: Boolean
        get() = icon != "aosp" || animation != "none"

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
                "pulse_ring",
                "ripple_glass",
                "prism_burst",
                "cyber_scan",
                "aura_glow",
                "starlight_vortex",
                "radar_sweep",
                "energy_helix",
                "quantum_dots",
                "iris_aperture",
                "warp_bloom",
            )

        fun parse(obj: JSONObject?): YasUdfpsConfig {
            if (obj == null) return DEFAULT
            val rawIcon = obj.optString("icon", "aosp").trim().lowercase()
            val mappedIcon = LEGACY_ICON_MAP[rawIcon] ?: rawIcon
            val icon = mappedIcon.takeIf { it in ICONS } ?: "aosp"
            val anim = obj.optString("animation", "none").takeIf { it in ANIMS } ?: "none"
            val uri = obj.optString("customUri", "").take(256)
            return YasUdfpsConfig(icon = icon, animation = anim, customUri = uri)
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
) {
    val isFullScreen: Boolean get() = mode == "fullscreen"

    companion object {
        val DEFAULT = YasAodConfig()
        private val MODES = setOf("partial", "fullscreen")
        private val MORPHS = setOf("fade", "outline", "thin", "scale_glide")

        fun parse(obj: JSONObject?): YasAodConfig {
            if (obj == null) return DEFAULT
            val mode = obj.optString("mode", "partial").takeIf { it in MODES } ?: "partial"
            val morph = obj.optString("clockMorph", "outline").takeIf { it in MORPHS } ?: "outline"
            return YasAodConfig(
                mode = mode,
                clockMorph = morph,
                showBattery = obj.optBoolean("showBattery", true),
                showNotifications = obj.optBoolean("showNotifications", true),
                signature = obj.optString("signature", "").take(64),
                accentColor = obj.optInt("accentColor", 0),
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
        get() = preset != "aosp" || wakeEnabled || customWakePath.isNotBlank()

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
    val aod = MutableStateFlow(YasAodConfig.DEFAULT)
    val lockChargingStyle = MutableStateFlow("none")
    val edgeLightingPulsing = MutableStateFlow(false)

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val navbarListeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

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
        glowPaint.shader =
            RadialGradient(
                cx,
                cy,
                r,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.argb(215, 0, 0, 0),
                    Color.BLACK,
                ),
                floatArrayOf(0f, 0.84f, 0.96f, 1f),
                Shader.TileMode.CLAMP,
            )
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
        glowPaint.shader =
            RadialGradient(
                originX,
                originY,
                r,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.argb((edgeAlpha * 0.25f).toInt(), 0, 0, 0),
                    Color.argb(edgeAlpha, 0, 0, 0),
                ),
                floatArrayOf(0f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(0f, 0f, w, h, glowPaint)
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
    private var previewLoop = false
    private var fingerprintActive = true
    private var aodMode = false
    private var loadedUri: String = ""
    @Volatile private var customBitmap: Bitmap? = null
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bitmapMatrix = Matrix()
    private val clipPath = Path()
    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val hexPath = Path()
    private val arcRect = RectF()

    private val animator =
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        repeatWhenAttached {
            lifecycleScope.launch {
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
        }
    }

    fun setFingerprintState(isFingerprint: Boolean, isAod: Boolean) {
        if (fingerprintActive == isFingerprint && aodMode == isAod) return
        fingerprintActive = isFingerprint
        aodMode = isAod
        syncVisibility()
        invalidate()
    }

    private fun syncVisibility() {
        visibility = if (fingerprintActive && config.isCustomActive) VISIBLE else GONE
    }

    private fun loadCustomBitmapAsync(uriStr: String) {
        if (uriStr == loadedUri && customBitmap != null) return
        loadedUri = uriStr
        Thread {
            val bmp =
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }.onFailure { Log.w("YasUdfps", "Custom icon load failed: $uriStr", it) }.getOrNull()
            if (loadedUri == uriStr) {
                customBitmap = bmp
                postInvalidate()
            }
        }.start()
    }

    fun setRecognizing(active: Boolean) {
        if (recognizing == active) return
        recognizing = active
        syncAnimator()
        invalidate()
    }

    /** Continuously animates recognizing effects inside KeyguardPreviewRenderer live studio. */
    fun setPreviewLoop(enabled: Boolean) {
        if (previewLoop == enabled) return
        previewLoop = enabled
        syncAnimator()
        invalidate()
    }

    private fun syncAnimator() {
        val shouldRun =
            fingerprintActive && config.animation != "none" && (recognizing || previewLoop) && isAttachedToWindow
        if (shouldRun && !animator.isRunning) {
            animator.start()
        } else if (!shouldRun && animator.isRunning) {
            animator.cancel()
            phase = 0f
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (!fingerprintActive || !config.isCustomActive) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = min(width, height) * 0.45f
        val density = resources.displayMetrics.density
        val aodAlpha = if (aodMode) 215 else 255

        // 1. Distinct interior biometric artwork OR user-uploaded custom icon
        when (config.icon) {
            "prism_ridges" -> {
                // Sculpted optical glass outer double ring + distinct layered biometric arches & core dot
                strokePaint.strokeWidth = 2.0f * density
                strokePaint.color = Color.argb(aodAlpha, 255, 255, 255)
                canvas.drawCircle(cx, cy, r * 0.96f, strokePaint)
                strokePaint.strokeWidth = 1.2f * density
                strokePaint.color = Color.argb((aodAlpha * 0.52f).toInt(), 255, 255, 255)
                canvas.drawCircle(cx, cy, r * 0.80f, strokePaint)
                // Interior concentric fingerprint ridges (3 sculpted symmetric arches + core)
                strokePaint.strokeWidth = 1.85f * density
                strokePaint.color = Color.argb(aodAlpha, 255, 255, 255)
                val scales = floatArrayOf(0.58f, 0.40f, 0.23f)
                val starts = floatArrayOf(-150f, -162f, -145f)
                val sweeps = floatArrayOf(120f, 144f, 110f)
                for (i in scales.indices) {
                    val ri = r * scales[i]
                    arcRect.set(cx - ri, cy - ri, cx + ri, cy + ri)
                    canvas.drawArc(arcRect, starts[i], sweeps[i], false, strokePaint)
                    canvas.drawArc(arcRect, starts[i] + 180f, sweeps[i] * 0.86f, false, strokePaint)
                }
                fillPaint.color = Color.argb(aodAlpha, 255, 255, 255)
                canvas.drawCircle(cx, cy, r * 0.085f, fillPaint)
            }
            "emerald_swirl" -> {
                val green = if (aodMode) Color.argb(225, 167, 243, 208) else Color.rgb(52, 211, 153)
                strokePaint.strokeWidth = 2.4f * density
                strokePaint.color = green
                arcRect.set(cx - r * 0.94f, cy - r * 0.94f, cx + r * 0.94f, cy + r * 0.94f)
                canvas.drawArc(arcRect, -55f, 125f, false, strokePaint)
                canvas.drawArc(arcRect, 125f, 125f, false, strokePaint)
                // Interior interlocking spiral biometric swirls
                strokePaint.strokeWidth = 1.9f * density
                for (i in 0 until 3) {
                    val ri = r * (0.62f - i * 0.18f)
                    arcRect.set(cx - ri, cy - ri, cx + ri, cy + ri)
                    val baseAng = i * 48f
                    canvas.drawArc(arcRect, baseAng, 145f, false, strokePaint)
                    strokePaint.color = Color.argb(180, Color.red(green), Color.green(green), Color.blue(green))
                    canvas.drawArc(arcRect, baseAng + 180f, 130f, false, strokePaint)
                    strokePaint.color = green
                }
                fillPaint.color = green
                canvas.drawCircle(cx, cy, r * 0.09f, fillPaint)
            }
            "dot_matrix" -> {
                val cyan = if (aodMode) Color.argb(225, 224, 242, 254) else Color.rgb(56, 189, 248)
                val violet = if (aodMode) Color.argb(190, 243, 232, 255) else Color.rgb(232, 121, 249)
                // Concentric precision radial dot-matrix rings (12 outer, 8 mid, 5 inner, 1 center)
                val ringCounts = intArrayOf(12, 8, 5)
                val ringRadii = floatArrayOf(0.82f, 0.54f, 0.27f)
                val dotSizes = floatArrayOf(0.068f, 0.062f, 0.056f)
                for (ring in ringCounts.indices) {
                    fillPaint.color = if (ring % 2 == 0) cyan else violet
                    val rr = r * ringRadii[ring]
                    val dr = r * dotSizes[ring]
                    val count = ringCounts[ring]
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
                val mint = if (aodMode) Color.argb(220, 167, 243, 208) else Color.rgb(80, 255, 190)
                // Nested geometric hexagons + central diamond core
                val scales = floatArrayOf(0.95f, 0.64f, 0.34f)
                val widths = floatArrayOf(2.1f, 1.7f, 1.5f)
                for (sIdx in scales.indices) {
                    hexPath.reset()
                    val hr = r * scales[sIdx]
                    for (i in 0 until 6) {
                        val ang = (i * 60.0 - 30.0) * PI / 180.0
                        val px = cx + (hr * cos(ang)).toFloat()
                        val py = cy + (hr * sin(ang)).toFloat()
                        if (i == 0) hexPath.moveTo(px, py) else hexPath.lineTo(px, py)
                    }
                    hexPath.close()
                    strokePaint.strokeWidth = widths[sIdx] * density
                    strokePaint.color =
                        if (sIdx == 1) Color.argb(175, Color.red(mint), Color.green(mint), Color.blue(mint))
                        else mint
                    canvas.drawPath(hexPath, strokePaint)
                }
                fillPaint.color = mint
                canvas.drawCircle(cx, cy, r * 0.09f, fillPaint)
            }
            "minimal_core" -> {
                strokePaint.strokeWidth = 1.4f * density
                strokePaint.color = Color.argb((aodAlpha * 0.65f).toInt(), 255, 255, 255)
                canvas.drawCircle(cx, cy, r * 0.90f, strokePaint)
                strokePaint.strokeWidth = 1.9f * density
                strokePaint.color = Color.argb(aodAlpha, 255, 255, 255)
                arcRect.set(cx - r * 0.48f, cy - r * 0.48f, cx + r * 0.48f, cy + r * 0.48f)
                canvas.drawArc(arcRect, -135f, 95f, false, strokePaint)
                canvas.drawArc(arcRect, 45f, 95f, false, strokePaint)
                fillPaint.color = Color.argb(aodAlpha, 255, 255, 255)
                canvas.drawCircle(cx, cy, r * 0.11f, fillPaint)
            }
            "star_lens" -> {
                val starCol = Color.argb(aodAlpha, 255, 255, 255)
                val accentCol = if (aodMode) Color.argb(190, 224, 242, 254) else Color.rgb(125, 211, 252)
                strokePaint.strokeWidth = 1.7f * density
                strokePaint.color = accentCol
                canvas.drawCircle(cx, cy, r * 0.88f, strokePaint)
                // Crisp 4-point optical star burst inside sensor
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
                fillPaint.color = starCol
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
                    // Fallback subtle ring while bitmap decodes
                    strokePaint.strokeWidth = 1.6f * density
                    strokePaint.color = Color.argb(180, 255, 255, 255)
                    canvas.drawCircle(cx, cy, r * 0.72f, strokePaint)
                }
            }
        }

        // 2. Pure Canvas recognizing animation (12 distinct 120 Hz biometric effects!)
        if ((recognizing || previewLoop) && config.animation != "none") {
            val animR = r * (0.92f + phase * 1.05f)
            val animAlpha = ((1f - phase) * 235f).toInt().coerceIn(0, 235)
            strokePaint.strokeWidth = 2.6f * density
            when (config.animation) {
                "pulse_ring" -> {
                    strokePaint.color = Color.argb(animAlpha, 255, 255, 255)
                    canvas.drawCircle(cx, cy, animR, strokePaint)
                }
                "ripple_glass" -> {
                    strokePaint.color = Color.argb(animAlpha, 170, 225, 255)
                    canvas.drawCircle(cx, cy, animR, strokePaint)
                    val p2 = (phase + 0.5f) % 1f
                    val r2 = r * (0.92f + p2 * 1.05f)
                    val a2 = ((1f - p2) * 195f).toInt().coerceIn(0, 195)
                    strokePaint.color = Color.argb(a2, 255, 255, 255)
                    canvas.drawCircle(cx, cy, r2, strokePaint)
                }
                "prism_burst" -> {
                    val innerR = r * (0.95f + phase * 0.35f)
                    val outerR = r * (1.15f + phase * 0.95f)
                    strokePaint.strokeWidth = 2.4f * density
                    for (i in 0 until 8) {
                        val ang = (i * 45.0 + phase * 28.0) * PI / 180.0
                        val cA = cos(ang).toFloat()
                        val sA = sin(ang).toFloat()
                        strokePaint.color =
                            if (i % 2 == 0) Color.argb(animAlpha, 125, 211, 252)
                            else Color.argb(animAlpha, 240, 171, 252)
                        canvas.drawLine(
                            cx + innerR * cA,
                            cy + innerR * sA,
                            cx + outerR * cA,
                            cy + outerR * sA,
                            strokePaint,
                        )
                    }
                }
                "cyber_scan" -> {
                    val startDeg = phase * 360f
                    strokePaint.color = Color.argb(235, 80, 255, 190)
                    arcRect.set(cx - r * 1.22f, cy - r * 1.22f, cx + r * 1.22f, cy + r * 1.22f)
                    canvas.drawArc(arcRect, startDeg, 120f, false, strokePaint)
                    strokePaint.color = Color.argb(195, 168, 85, 247)
                    canvas.drawArc(arcRect, startDeg + 180f, 95f, false, strokePaint)
                }
                "aura_glow" -> {
                    val breathe = 0.65f + 0.35f * sin(phase * 2f * PI).toFloat()
                    fillPaint.color = Color.argb((125f * breathe).toInt(), 110, 195, 255)
                    canvas.drawCircle(cx, cy, r * (1.12f + 0.42f * breathe), fillPaint)
                }
                "starlight_vortex" -> {
                    val orbitR = r * 1.28f
                    for (i in 0 until 6) {
                        val baseAng = (phase * 360.0 + i * 60.0) * PI / 180.0
                        for (tail in 0 until 3) {
                            val a = baseAng - tail * 0.14
                            val tr = orbitR - tail * r * 0.06f
                            fillPaint.color =
                                if (i % 2 == 0) Color.argb(230 - tail * 70, 255, 255, 255)
                                else Color.argb(230 - tail * 70, 147, 197, 253)
                            canvas.drawCircle(
                                cx + (tr * cos(a)).toFloat(),
                                cy + (tr * sin(a)).toFloat(),
                                (3.6f - tail * 0.9f) * density,
                                fillPaint,
                            )
                        }
                    }
                }
                "radar_sweep" -> {
                    val sweepR = r * 1.38f
                    strokePaint.strokeWidth = 1.4f * density
                    strokePaint.color = Color.argb(95, 52, 211, 153)
                    canvas.drawCircle(cx, cy, sweepR, strokePaint)
                    arcRect.set(cx - sweepR, cy - sweepR, cx + sweepR, cy + sweepR)
                    strokePaint.strokeWidth = 4.2f * density
                    strokePaint.color = Color.argb(225, 52, 211, 153)
                    canvas.drawArc(arcRect, phase * 360f, 68f, false, strokePaint)
                    val tipAng = (phase * 360.0 + 68.0) * PI / 180.0
                    strokePaint.strokeWidth = 2.0f * density
                    canvas.drawLine(
                        cx + (r * 0.94f * cos(tipAng)).toFloat(),
                        cy + (r * 0.94f * sin(tipAng)).toFloat(),
                        cx + (sweepR * cos(tipAng)).toFloat(),
                        cy + (sweepR * sin(tipAng)).toFloat(),
                        strokePaint,
                    )
                }
                "energy_helix" -> {
                    val baseR = r * 1.25f
                    val amp = r * 0.22f
                    val deg = phase * 360f
                    strokePaint.strokeWidth = 2.4f * density
                    val rA = baseR + amp * sin(phase * 2.0 * PI).toFloat()
                    val rB = baseR - amp * sin(phase * 2.0 * PI).toFloat()
                    arcRect.set(cx - rA, cy - rA, cx + rA, cy + rA)
                    strokePaint.color = Color.argb(220, 56, 189, 248)
                    canvas.drawArc(arcRect, deg, 160f, false, strokePaint)
                    arcRect.set(cx - rB, cy - rB, cx + rB, cy + rB)
                    strokePaint.color = Color.argb(220, 232, 121, 249)
                    canvas.drawArc(arcRect, -deg + 90f, 160f, false, strokePaint)
                }
                "quantum_dots" -> {
                    val ringR = r * (0.98f + phase * 0.78f)
                    val dotR = (3.4f * (1f - phase * 0.55f)) * density
                    for (i in 0 until 12) {
                        val ang = (i * 30.0 + phase * 45.0) * PI / 180.0
                        fillPaint.color =
                            if (i % 3 == 0) Color.argb(animAlpha, 56, 189, 248)
                            else if (i % 3 == 1) Color.argb(animAlpha, 167, 139, 250)
                            else Color.argb(animAlpha, 255, 255, 255)
                        canvas.drawCircle(
                            cx + (ringR * cos(ang)).toFloat(),
                            cy + (ringR * sin(ang)).toFloat(),
                            dotR,
                            fillPaint,
                        )
                    }
                }
                "iris_aperture" -> {
                    val bladeR = r * (1.06f + 0.34f * sin(phase * PI).toFloat())
                    strokePaint.strokeWidth = 2.2f * density
                    strokePaint.color = Color.argb(225, 224, 242, 254)
                    for (i in 0 until 6) {
                        val a1 = (i * 60.0 + phase * 120.0) * PI / 180.0
                        val a2 = a1 + 0.85
                        canvas.drawLine(
                            cx + (bladeR * cos(a1)).toFloat(),
                            cy + (bladeR * sin(a1)).toFloat(),
                            cx + (bladeR * 1.18f * cos(a2)).toFloat(),
                            cy + (bladeR * 1.18f * sin(a2)).toFloat(),
                            strokePaint,
                        )
                    }
                }
                "warp_bloom" -> {
                    val tints =
                        intArrayOf(
                            Color.rgb(56, 189, 248),
                            Color.rgb(192, 132, 252),
                            Color.rgb(255, 255, 255),
                        )
                    for (k in 0 until 3) {
                        val pk = (phase + k * 0.33f) % 1f
                        val rk = r * (0.90f + pk * pk * 1.18f)
                        val ak = ((1f - pk) * 225f).toInt().coerceIn(0, 225)
                        strokePaint.strokeWidth = (3.2f - pk * 1.8f) * density
                        strokePaint.color =
                            Color.argb(ak, Color.red(tints[k]), Color.green(tints[k]), Color.blue(tints[k]))
                        canvas.drawCircle(cx, cy, rk, strokePaint)
                    }
                }
            }
        }
    }

    companion object {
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
                if (isWake && cfg.customWakePath.isNotBlank()) {
                    val file = File(cfg.customWakePath)
                    if (file.exists() && file.canRead()) {
                        val mp = MediaPlayer()
                        mp.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        mp.setDataSource(file.absolutePath)
                        mp.setOnCompletionListener { it.release() }
                        mp.setOnErrorListener { player, _, _ ->
                            player.release()
                            true
                        }
                        mp.prepare()
                        mp.start()
                        return@launch
                    }
                }
                val tone =
                    when {
                        isCharge -> ToneGenerator.TONE_PROP_ACK
                        isWake && cfg.preset == "retro" -> ToneGenerator.TONE_PROP_BEEP2
                        isWake -> ToneGenerator.TONE_PROP_BEEP
                        else -> ToneGenerator.TONE_PROP_NACK
                    }
                val tg = ToneGenerator(AudioManager.STREAM_SYSTEM, 42)
                tg.startTone(tone, 65)
                android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed({ runCatching { tg.release() } }, 140L)
            } catch (t: Throwable) {
                Log.w("YasSoundSuite", "Sound cue skipped", t)
            }
        }
    }
}
