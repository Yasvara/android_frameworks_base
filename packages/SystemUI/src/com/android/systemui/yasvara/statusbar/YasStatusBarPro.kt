/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.statusbar

import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.util.TypedValue
import android.view.DisplayCutout
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.android.app.animation.Interpolators
import com.android.systemui.Dependency
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.DarkIconDispatcher
import com.android.systemui.statusbar.CommandQueue
import com.android.systemui.yasvara.theme.YasStatusBarProConfig
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Process-wide live state for Sprint 3B Status Bar & Notification Bar Pro features.
 * Published by [com.android.systemui.yasvara.theme.StatusIconSetsStarter] with zero restart.
 */
object YasStatusBarPolicy {
    val state = MutableStateFlow(YasStatusBarProConfig.DEFAULT)

    @JvmStatic
    val current: YasStatusBarProConfig
        get() = state.value
}

/**
 * Clean optical vector drawable for VoLTE / HD voice badges, matched to AOSP's
 * `status_bar_mobile_type_size` (~11.5dp) height so `[HD]` and `5G` never collide or look cramped.
 */
class YasVolteDrawable(
    context: Context,
    private val style: String,
) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val heightPx = (11.5f * density).roundToInt()
    private val widthPx =
        when (style) {
            "volte_box", "volte" -> (22.5f * density).roundToInt()
            "coloros_hd" -> (19.5f * density).roundToInt()
            "hd_minimal" -> (14.5f * density).roundToInt()
            else -> (17.5f * density).roundToInt() // "hyperos_hd", "filled_hd"
        }

    private var tintList: ColorStateList? = null
    private var alphaVal = 255
    private val rect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.05f * density
        }
    private val textPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            isSubpixelText = true
        }

    override fun getIntrinsicWidth(): Int = widthPx

    override fun getIntrinsicHeight(): Int = heightPx

    override fun setTintList(tint: ColorStateList?) {
        tintList = tint
        invalidateSelf()
    }

    override fun isStateful(): Boolean = tintList?.isStateful == true

    override fun onStateChange(state: IntArray): Boolean {
        invalidateSelf()
        return tintList?.isStateful == true
    }

    override fun setAlpha(alpha: Int) {
        alphaVal = alpha
        invalidateSelf()
    }

    override fun getAlpha(): Int = alphaVal

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        textPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun draw(canvas: Canvas) {
        val color = tintList?.getColorForState(state, tintList!!.defaultColor) ?: Color.WHITE
        val a = (alphaVal * Color.alpha(color)) / 255
        fillPaint.color = color
        fillPaint.alpha = a
        strokePaint.color = color
        strokePaint.alpha = a
        textPaint.color = color
        textPaint.alpha = a

        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        when (style) {
            "volte_box", "volte" -> {
                strokePaint.strokeWidth = 1.0f * density
                val inset = strokePaint.strokeWidth * 0.5f + 0.5f * density
                rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                val r = 2.4f * density
                canvas.drawRoundRect(rect, r, r, strokePaint)
                textPaint.textSize = h * 0.52f
                val fm = textPaint.fontMetrics
                val cy = b.exactCenterY() - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText("VoLTE", b.exactCenterX(), cy, textPaint)
            }
            "coloros_hd" -> {
                // ColorOS 16: sleek thin-stroke full pill capsule
                strokePaint.strokeWidth = 0.9f * density
                val inset = strokePaint.strokeWidth * 0.5f + 0.4f * density
                rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                val r = rect.height() * 0.5f
                canvas.drawRoundRect(rect, r, r, strokePaint)
                textPaint.textSize = h * 0.58f
                val fm = textPaint.fontMetrics
                val cy = b.exactCenterY() - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText("HD", b.exactCenterX(), cy, textPaint)
            }
            "filled_hd" -> {
                // Inverted solid pill with crisp contrasting HD text
                val inset = 0.5f * density
                rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                val r = 2.8f * density
                canvas.drawRoundRect(rect, r, r, fillPaint)
                val lum =
                    (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
                textPaint.color = if (lum > 0.5f) Color.BLACK else Color.WHITE
                textPaint.alpha = a
                textPaint.textSize = h * 0.64f
                val fm = textPaint.fontMetrics
                val cy = b.exactCenterY() - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText("HD", b.exactCenterX(), cy, textPaint)
            }
            "hd_minimal" -> {
                // Text-only bare HD
                textPaint.textSize = h * 0.82f
                val fm = textPaint.fontMetrics
                val cy = b.exactCenterY() - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText("HD", b.exactCenterX(), cy, textPaint)
            }
            else -> {
                // "hyperos_hd" / "pill_hd": bold HyperOS rounded rectangle outline + crisp HD
                strokePaint.strokeWidth = 1.2f * density
                val inset = strokePaint.strokeWidth * 0.5f + 0.4f * density
                rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                val r = 2.8f * density
                canvas.drawRoundRect(rect, r, r, strokePaint)
                textPaint.textSize = h * 0.62f
                val fm = textPaint.fontMetrics
                val cy = b.exactCenterY() - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText("HD", b.exactCenterX(), cy, textPaint)
            }
        }
    }
}

/**
 * Live Status Bar Network Traffic / Internet Speed meter.
 * Supports:
 * - `compact_stack`: 1-icon stacked 2-row compact layout (`1.20` bold over `MB/s` micro unit)
 * - `dual_stack`: 2-row simultaneous Down + Up (`↓1.2M` over `↑240K`)
 * - `single_line`: crisp inline speed (`1.2 MB/s`)
 * Full direction (`total`, `max`, `download`, `upload`, `both`), unit (`auto_bytes`, `auto_bits`,
 * `kbps`, `mbps`, `mbits`), refresh interval (`500`/`1000`/`2000 ms`), arrows, and optional
 * auto-hide threshold (OFF by default so live speed is visible immediately even at `0.0 KB/s`).
 * Rates come from the `pantaud` snapshot. The interval only throttles status-bar invalidation.
 * Strictly zero overhead when OFF or screen OFF.
 */
class YasTrafficView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs), DarkIconDispatcher.DarkReceiver {

    private val powerManager = context.getSystemService(PowerManager::class.java)
    private var mode: String = "off"
    private var direction: String = "total"
    private var unit: String = "auto_bytes"
    private var autoHide: Boolean = false
    private var autoHideKbps: Int = 0
    private var intervalMs: Long = 1000L
    private var showArrows: Boolean = false
    private var screenOn: Boolean = true
    private var running: Boolean = false
    private var lastPaintMs: Long = 0L
    private val fmtBuf = StringBuilder(32)

    private val onSample: (PantauStatusFeed.Sample) -> Unit = onSample@{ sample ->
        if (!running || !sample.netFresh) return@onSample
        val now = SystemClock.elapsedRealtime()
        if (lastPaintMs != 0L && now - lastPaintMs < intervalMs) return@onSample
        lastPaintMs = now
        renderRates(sample.rxBps, sample.txBps)
    }

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        syncLoop()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        syncLoop()
                    }
                }
            }
        }
    private var receiverRegistered = false

    init {
        gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
        includeFontPadding = false
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.2f)
        setLineSpacing(0f, 0.84f)
        setTextColor(Color.WHITE)
        visibility = GONE
        val padEnd = (4f * resources.displayMetrics.density).roundToInt()
        setPaddingRelative(0, 0, padEnd, 0)
        repeatWhenAttached {
            lifecycleScope.launch {
                YasStatusBarPolicy.state.collect { cfg ->
                    mode = cfg.trafficMode
                    direction = cfg.trafficDirection
                    unit = cfg.trafficUnit
                    autoHide = cfg.trafficAutoHide
                    autoHideKbps = cfg.trafficAutoHideKbps
                    intervalMs = cfg.trafficIntervalMs.toLong().coerceIn(500L, 5000L)
                    showArrows = cfg.trafficShowArrows
                    screenOn = powerManager?.isInteractive != false
                    syncReceiver()
                    syncLoop()
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopLoop()
        unregisterScreenReceiver()
    }

    override fun onDarkChanged(areas: ArrayList<Rect>?, darkIntensity: Float, tint: Int) {
        setTextColor(DarkIconDispatcher.getTint(areas, this, tint))
    }

    private fun syncReceiver() {
        val needed = mode != "off" && isAttachedToWindow
        if (needed && !receiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            context.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        } else if (!needed && receiverRegistered) {
            unregisterScreenReceiver()
        }
    }

    private fun unregisterScreenReceiver() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {}
        receiverRegistered = false
    }

    private fun applyTypographyForMode() {
        when (mode) {
            "compact_stack" -> {
                maxLines = 2
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.6f)
                setLineSpacing(0f, 0.82f)
            }
            "dual_stack" -> {
                maxLines = 2
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.4f)
                setLineSpacing(0f, 0.84f)
            }
            else -> {
                maxLines = 1
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                setLineSpacing(0f, 1.0f)
            }
        }
    }

    private fun syncLoop() {
        val active = mode != "off" && screenOn && isAttachedToWindow
        if (active) {
            applyTypographyForMode()
            if (!running) {
                running = true
                lastPaintMs = 0L
                PantauStatusFeed.addListener(onSample)
                PantauStatusFeed.setNetClient(this, context, true)
                renderRates(0L, 0L)
            }
        } else {
            stopLoop()
            visibility = GONE
        }
    }

    private fun stopLoop() {
        if (!running) return
        running = false
        PantauStatusFeed.setNetClient(this, context, false)
        PantauStatusFeed.removeListener(onSample)
    }

    private fun renderRates(rxRate: Long, txRate: Long) {
        val effectiveRate =
            when (direction) {
                "download" -> rxRate
                "upload" -> txRate
                "max" -> maxOf(rxRate, txRate)
                else -> rxRate + txRate
            }
        if (autoHide) {
            val thresholdBytes = autoHideKbps.coerceAtLeast(1).toLong() * 1024L
            if (effectiveRate < thresholdBytes && rxRate < thresholdBytes && txRate < thresholdBytes) {
                if (visibility != GONE) visibility = GONE
                return
            }
        }

        fmtBuf.setLength(0)
        val next: CharSequence =
            if (mode == "dual_stack" || direction == "both") {
                fmtBuf.append('↓')
                appendCompactInline(fmtBuf, rxRate)
                fmtBuf.append('\n').append('↑')
                appendCompactInline(fmtBuf, txRate)
                fmtBuf.toString()
            } else if (mode == "compact_stack") {
                val (numStr, unitStr) = formatSplit(effectiveRate)
                val prefix =
                    if (!showArrows) ""
                    else when (direction) {
                        "download" -> "↓"
                        "upload" -> "↑"
                        "max" -> if (txRate > rxRate) "↑" else "↓"
                        else -> ""
                    }
                val topLine = "$prefix$numStr"
                val span = android.text.SpannableStringBuilder(topLine).append('\n').append(unitStr)
                span.setSpan(
                    android.text.style.RelativeSizeSpan(0.76f),
                    topLine.length + 1,
                    span.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                span
            } else {
                val prefix =
                    if (!showArrows) ""
                    else when (direction) {
                        "download" -> "↓"
                        "upload" -> "↑"
                        "max" -> if (txRate > rxRate) "↑" else "↓"
                        else -> ""
                    }
                val (numStr, unitStr) = formatSplit(effectiveRate)
                fmtBuf.append(prefix).append(numStr).append(' ').append(unitStr)
                fmtBuf.toString()
            }
        // Same digits must not invalidate: a frame here resets the 1100 ms idle timer.
        if (text?.toString() != next.toString()) text = next
        if (visibility != VISIBLE) visibility = VISIBLE
    }

    private fun formatSplit(bytesPerSec: Long): Pair<String, String> {
        val b = bytesPerSec.coerceAtLeast(0L)
        return when (unit) {
            "auto_bits" -> {
                val bits = b * 8.0
                when {
                    bits >= 1_000_000_000.0 -> "%.2f".format(bits / 1_000_000_000.0) to "Gbps"
                    bits >= 1_000_000.0 -> {
                        val v = bits / 1_000_000.0
                        (if (v >= 100.0) "%.0f".format(v) else if (v >= 10.0) "%.1f".format(v) else "%.2f".format(v)) to "Mbps"
                    }
                    bits >= 1_000.0 -> {
                        val v = bits / 1_000.0
                        (if (v >= 100.0) "%.0f".format(v) else "%.1f".format(v)) to "Kbps"
                    }
                    else -> "%.0f".format(bits) to "bps"
                }
            }
            "kbps" -> {
                val kb = b / 1024.0
                (if (kb >= 100.0) "%.0f".format(kb) else "%.1f".format(kb)) to "KB/s"
            }
            "mbps" -> {
                val mb = b / (1024.0 * 1024.0)
                (if (mb >= 10.0) "%.1f".format(mb) else "%.2f".format(mb)) to "MB/s"
            }
            "mbits" -> {
                val mbit = (b * 8.0) / 1_000_000.0
                (if (mbit >= 10.0) "%.1f".format(mbit) else "%.2f".format(mbit)) to "Mbps"
            }
            else -> {
                // auto_bytes
                when {
                    b >= 1024L * 1024L * 1024L -> "%.2f".format(b / (1024.0 * 1024.0 * 1024.0)) to "GB/s"
                    b >= 1024L * 1024L -> {
                        val mb = b / (1024.0 * 1024.0)
                        (if (mb >= 100.0) "%.0f".format(mb) else if (mb >= 10.0) "%.1f".format(mb) else "%.2f".format(mb)) to "MB/s"
                    }
                    b >= 1024L -> {
                        val kb = b / 1024.0
                        (if (kb >= 100.0) "%.0f".format(kb) else "%.1f".format(kb)) to "KB/s"
                    }
                    else -> "$b" to "B/s"
                }
            }
        }
    }

    private fun appendCompactInline(sb: StringBuilder, bytesPerSec: Long) {
        val (num, u) = formatSplit(bytesPerSec)
        val shortUnit =
            when (u) {
                "GB/s" -> "G"
                "MB/s" -> "M"
                "KB/s" -> "K"
                "B/s" -> "B"
                "Gbps" -> "Gb"
                "Mbps" -> "Mb"
                "Kbps" -> "Kb"
                else -> "b"
            }
        sb.append(num).append(shortUnit)
    }
}

/**
 * Live Status Bar Total System Power Draw / Watt meter (e.g. `3.4W` on battery, `⚡28.5W` charging).
 * Watts come from the `pantaud` snapshot (`power_mw`). The charging glyph still follows
 * `ACTION_BATTERY_CHANGED`. Strictly zero overhead when disabled or screen OFF.
 */
class YasChargingWattView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs), DarkIconDispatcher.DarkReceiver {

    private val powerManager = context.getSystemService(PowerManager::class.java)
    private var enabled = false
    private var charging = false
    private var screenOn = true
    private var running = false
    private var receiverRegistered = false
    private var lastMw = 0
    private var haveMw = false

    private val onSample: (PantauStatusFeed.Sample) -> Unit = onSample@{ sample ->
        if (!running || !sample.powerFresh) return@onSample
        lastMw = sample.powerMw
        haveMw = true
        renderWatt()
    }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val status =
                            intent.getIntExtra(
                                BatteryManager.EXTRA_STATUS,
                                BatteryManager.BATTERY_STATUS_UNKNOWN,
                            )
                        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                        charging =
                            plugged != 0 &&
                                (status == BatteryManager.BATTERY_STATUS_CHARGING ||
                                    status == BatteryManager.BATTERY_STATUS_FULL)
                        if (running) renderWatt()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        syncLoop()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        syncLoop()
                    }
                }
            }
        }

    init {
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        maxLines = 1
        setTextColor(Color.WHITE)
        visibility = GONE
        val pad = (3f * resources.displayMetrics.density).roundToInt()
        setPaddingRelative(pad, 0, pad, 0)
        repeatWhenAttached {
            lifecycleScope.launch {
                YasStatusBarPolicy.state.collect { cfg ->
                    enabled = cfg.showChargingWatt
                    screenOn = powerManager?.isInteractive != false
                    syncReceiver()
                    syncLoop()
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopLoop()
        unregisterReceiverSafe()
    }

    override fun onDarkChanged(areas: ArrayList<Rect>?, darkIntensity: Float, tint: Int) {
        setTextColor(DarkIconDispatcher.getTint(areas, this, tint))
    }

    private fun syncReceiver() {
        val needed = enabled && isAttachedToWindow
        if (needed && !receiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            val sticky =
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            if (sticky != null) {
                receiver.onReceive(context, sticky)
            }
            receiverRegistered = true
        } else if (!needed && receiverRegistered) {
            unregisterReceiverSafe()
        }
    }

    private fun unregisterReceiverSafe() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {}
        receiverRegistered = false
    }

    private fun syncLoop() {
        // Always active when enabled & screen is ON (tracks total device power draw on battery AND charging!)
        val active = enabled && screenOn && isAttachedToWindow
        if (active) {
            if (!running) {
                running = true
                haveMw = false
                PantauStatusFeed.addListener(onSample)
                PantauStatusFeed.setPowerClient(this, context, true)
            }
        } else {
            stopLoop()
            visibility = GONE
        }
    }

    private fun stopLoop() {
        if (!running) return
        running = false
        haveMw = false
        PantauStatusFeed.setPowerClient(this, context, false)
        PantauStatusFeed.removeListener(onSample)
    }

    private fun renderWatt() {
        if (!haveMw) return
        val watts = lastMw / 1000f
        val formatted = "%.1fW".format(watts)
        val next = if (charging) "⚡$formatted" else formatted
        if (text?.toString() != next) text = next
        if (visibility != VISIBLE) visibility = VISIBLE
    }
}

/**
 * Thin `1..3dp` top-edge Battery Bar inside [PhoneStatusBarView].
 * Zero overhead (`GONE`, no broadcast receiver) when `batteryBarDp == 0`.
 */
class YasBatteryBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs), DarkIconDispatcher.DarkReceiver {

    private var heightDp = 0
    private var level = 100
    private var charging = false
    private var baseTint = Color.WHITE
    private var receiverRegistered = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                level = ((rawLevel * 100) / scale).coerceIn(0, 100)
                charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                invalidate()
            }
        }

    init {
        visibility = GONE
        repeatWhenAttached {
            lifecycleScope.launch {
                YasStatusBarPolicy.state.collect { cfg ->
                    heightDp = cfg.batteryBarDp.coerceIn(0, 3)
                    syncState()
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unregisterSafe()
    }

    override fun onDarkChanged(areas: ArrayList<Rect>?, darkIntensity: Float, tint: Int) {
        baseTint = tint
        if (heightDp > 0) invalidate()
    }

    private fun syncState() {
        val active = heightDp > 0 && isAttachedToWindow
        if (active) {
            if (!receiverRegistered) {
                val sticky =
                    context.registerReceiver(
                        receiver,
                        IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                        Context.RECEIVER_NOT_EXPORTED,
                    )
                if (sticky != null) receiver.onReceive(context, sticky)
                receiverRegistered = true
            }
            visibility = VISIBLE
            invalidate()
        } else {
            unregisterSafe()
            visibility = GONE
        }
    }

    private fun unregisterSafe() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {}
        receiverRegistered = false
    }

    override fun onDraw(canvas: Canvas) {
        if (heightDp <= 0) return
        val hPx = heightDp * resources.displayMetrics.density
        val barW = width * (level / 100f)
        paint.color =
            when {
                charging -> 0xFF34C759.toInt()
                level <= 15 -> 0xFFFF3B30.toInt()
                else -> baseTint
            }
        canvas.drawRect(0f, 0f, barW, hPx, paint)
    }
}

/**
 * Circular battery ring around the top camera punch-hole cutout (`DisplayCutout`).
 * Renders in a fixed, non-touchable `TYPE_STATUS_BAR_ADDITIONAL` overlay window pinned to the
 * cached camera cutout coordinates so WindowManager's upward `TYPE_STATUS_BAR` slide-out
 * animation (fullscreen / immersive hide) or any parent `translationY` shift can never detach the
 * ring upward from the punch-hole. Hide/show transitions animate `alpha` only in place.
 * Zero overhead (`GONE`, no receiver, no overlay window) when `cutoutRing == false`.
 */
class YasCutoutRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs), DarkIconDispatcher.DarkReceiver {

    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val windowManager = context.getSystemService(WindowManager::class.java)

    private var enabled = false
    private var level = 100
    private var charging = false
    private var baseTint = Color.WHITE
    private var screenOn = true
    private var statusBarWindowVisible = true
    private var receiverRegistered = false
    private var commandQueue: CommandQueue? = null
    private var commandQueueRegistered = false
    private var preDrawRegistered = false

    private var cachedRotation = -1
    private var hasCachedCutout = false
    private var cachedDisplayCx = 0f
    private var cachedDisplayCy = 0f
    private var cachedBaseRadius = 0f

    private var overlayView: RingOverlayView? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var overlayAttached = false
    private var targetVisible = false

    private val screenLoc = IntArray(2)
    private val cutoutBounds = RectF()
    private val topRectPath = Path()
    private val topCutoutPath = Path()
    private val arcRect = RectF()
    private val bgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val fgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
                        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                        level = ((rawLevel * 100) / scale).coerceIn(0, 100)
                        charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                        invalidateRing()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        updateRingVisibility(animate = true)
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        updateRingVisibility(animate = false)
                    }
                }
            }
        }

    private val commandQueueCallback =
        object : CommandQueue.Callbacks {
            override fun setWindowState(displayId: Int, window: Int, state: Int) {
                val myDisplayId = display?.displayId ?: context.displayId
                if (displayId != myDisplayId || window != StatusBarManager.WINDOW_STATUS_BAR) {
                    return
                }
                val visible = state == StatusBarManager.WINDOW_STATE_SHOWING
                if (statusBarWindowVisible != visible) {
                    statusBarWindowVisible = visible
                    post { updateRingVisibility(animate = true) }
                }
            }
        }

    private val preDrawListener =
        ViewTreeObserver.OnPreDrawListener {
            if (!overlayAttached && enabled) {
                syncFallbackTranslation()
            }
            true
        }

    init {
        visibility = GONE
        repeatWhenAttached {
            lifecycleScope.launch {
                YasStatusBarPolicy.state.collect { cfg ->
                    enabled = cfg.cutoutRing
                    syncState()
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animate().cancel()
        unregisterSafe()
        removeOverlayImmediate()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        if (!enabled || !isAttachedToWindow) return
        resolveAndCacheCutout(rootWindowInsets)
        if (hasCachedCutout) {
            ensureOrUpdateOverlay()
        }
        updateRingVisibility(animate = false)
        invalidateRing()
    }

    override fun onDarkChanged(areas: ArrayList<Rect>?, darkIntensity: Float, tint: Int) {
        baseTint = tint
        if (enabled) invalidateRing()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (enabled && isAttachedToWindow) {
            resolveAndCacheCutout(insets)
            if (hasCachedCutout) {
                ensureOrUpdateOverlay()
            }
            updateRingVisibility(animate = !targetVisible)
            invalidateRing()
        }
        return super.onApplyWindowInsets(insets)
    }

    private fun syncState() {
        val active = enabled && isAttachedToWindow
        if (active) {
            screenOn = powerManager?.isInteractive != false
            registerSafe()
            visibility = VISIBLE
            resolveAndCacheCutout(rootWindowInsets)
            if (hasCachedCutout) {
                ensureOrUpdateOverlay()
            }
            updateRingVisibility(animate = true)
            invalidateRing()
        } else {
            unregisterSafe()
            updateRingVisibility(animate = isAttachedToWindow, removeOverlayOnHide = true)
            if (!isAttachedToWindow) {
                removeOverlayImmediate()
                visibility = GONE
            }
        }
    }

    private fun registerSafe() {
        if (!receiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            val sticky =
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            if (sticky != null) receiver.onReceive(context, sticky)
            receiverRegistered = true
        }
        if (!commandQueueRegistered) {
            try {
                val cq = commandQueue ?: Dependency.get(CommandQueue::class.java).also { commandQueue = it }
                cq.addCallback(commandQueueCallback)
                commandQueueRegistered = true
            } catch (_: Throwable) {}
        }
        if (!preDrawRegistered && viewTreeObserver.isAlive) {
            viewTreeObserver.addOnPreDrawListener(preDrawListener)
            preDrawRegistered = true
        }
    }

    private fun unregisterSafe() {
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {}
            receiverRegistered = false
        }
        if (commandQueueRegistered) {
            try {
                commandQueue?.removeCallback(commandQueueCallback)
            } catch (_: Throwable) {}
            commandQueueRegistered = false
        }
        if (preDrawRegistered) {
            if (viewTreeObserver.isAlive) {
                viewTreeObserver.removeOnPreDrawListener(preDrawListener)
            }
            preDrawRegistered = false
        }
    }

    private fun resolveAndCacheCutout(insets: WindowInsets?): Boolean {
        val rotation = display?.rotation ?: context.display?.rotation ?: Surface.ROTATION_0
        if (rotation != cachedRotation) {
            cachedRotation = rotation
            hasCachedCutout = false
        }

        val cutout: DisplayCutout? =
            insets?.displayCutout ?: display?.cutout ?: context.display?.cutout
        val topRect = cutout?.boundingRectTop
        if (cutout == null || topRect == null || topRect.isEmpty) {
            // Preserve the cached cutout coordinates for the current rotation so transient
            // inset collapse during hide animations never pulls the ring upward toward y=0.
            return hasCachedCutout
        }

        // Use the actual punch-hole path bounds (not boundingRectTop, which starts at y=0 and
        // pulls centerY upward toward the top edge of the display). Intersect with topRect into a
        // reusable Path so we never mutate the system-cached cutoutPath and ignore bottom cutouts.
        var hasPathBounds = false
        val cutoutPath = cutout.cutoutPath
        if (cutoutPath != null && !cutoutPath.isEmpty) {
            topRectPath.rewind()
            topRectPath.addRect(
                topRect.left.toFloat(),
                topRect.top.toFloat(),
                topRect.right.toFloat(),
                topRect.bottom.toFloat(),
                Path.Direction.CW,
            )
            topCutoutPath.rewind()
            if (topCutoutPath.op(cutoutPath, topRectPath, Path.Op.INTERSECT) && !topCutoutPath.isEmpty) {
                topCutoutPath.computeBounds(cutoutBounds)
                hasPathBounds = !cutoutBounds.isEmpty
            }
        }

        if (hasPathBounds) {
            cachedDisplayCx = cutoutBounds.centerX()
            cachedDisplayCy = cutoutBounds.centerY()
            cachedBaseRadius = min(cutoutBounds.width(), cutoutBounds.height()) * 0.5f
        } else {
            cachedBaseRadius = min(topRect.width(), topRect.height()) * 0.5f
            cachedDisplayCx = topRect.exactCenterX()
            cachedDisplayCy =
                if (topRect.top == 0 && topRect.height() > topRect.width()) {
                    topRect.bottom - cachedBaseRadius
                } else {
                    topRect.exactCenterY()
                }
        }
        hasCachedCutout = cachedBaseRadius > 0f
        return hasCachedCutout
    }

    private fun ringRadiusPx(): Float {
        val density = resources.displayMetrics.density
        val strokePx = STROKE_DP * density
        val pad = strokePx * 0.6f + 1.5f * density
        return cachedBaseRadius + pad
    }

    private fun ensureOrUpdateOverlay() {
        val wm = windowManager ?: return
        if (!hasCachedCutout) return

        val density = resources.displayMetrics.density
        val strokePx = STROKE_DP * density
        val marginPx = ceil((strokePx * 0.5f + 2f * density).toDouble()).toInt()
        val boxHalf = ceil((ringRadiusPx() + marginPx).toDouble()).toInt().coerceAtLeast(1)
        val boxSize = boxHalf * 2
        val winX = (cachedDisplayCx - boxHalf).roundToInt()
        val winY = (cachedDisplayCy - boxHalf).roundToInt()

        if (!overlayAttached) {
            val view =
                RingOverlayView(context).apply {
                    alpha = 0f
                    visibility = INVISIBLE
                    isForceDarkAllowed = false
                }
            val lp =
                WindowManager.LayoutParams(
                    boxSize,
                    boxSize,
                    winX,
                    winY,
                    WindowManager.LayoutParams.TYPE_STATUS_BAR_ADDITIONAL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    setFitInsetsTypes(0)
                    privateFlags =
                        privateFlags or
                            WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS or
                            WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION or
                            WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                            WindowManager.LayoutParams.PRIVATE_FLAG_COLOR_SPACE_AGNOSTIC
                    title = "YasCutoutRing"
                }
            try {
                wm.addView(view, lp)
                overlayView = view
                overlayLp = lp
                overlayAttached = true
                setWillNotDraw(true)
            } catch (_: Throwable) {
                overlayView = null
                overlayLp = null
                overlayAttached = false
                setWillNotDraw(false)
            }
        } else {
            val view = overlayView ?: return
            val lp = overlayLp ?: return
            if (lp.x != winX || lp.y != winY || lp.width != boxSize || lp.height != boxSize) {
                lp.x = winX
                lp.y = winY
                lp.width = boxSize
                lp.height = boxSize
                try {
                    wm.updateViewLayout(view, lp)
                } catch (_: Throwable) {}
            }
        }
    }

    private fun removeOverlayImmediate() {
        val view = overlayView
        if (view != null) {
            view.animate().cancel()
            if (overlayAttached) {
                try {
                    windowManager?.removeViewImmediate(view)
                } catch (_: Throwable) {}
            }
        }
        overlayView = null
        overlayLp = null
        overlayAttached = false
        targetVisible = false
        setWillNotDraw(false)
    }

    private fun updateRingVisibility(animate: Boolean, removeOverlayOnHide: Boolean = false) {
        val shouldShow =
            enabled && isAttachedToWindow && hasCachedCutout && statusBarWindowVisible && screenOn
        val target: View =
            if (overlayAttached) {
                overlayView ?: return
            } else {
                this
            }

        if (shouldShow) {
            targetVisible = true
            target.animate().cancel()
            if (overlayAttached) {
                target.translationY = 0f
            } else {
                syncFallbackTranslation()
            }
            if (target.visibility != VISIBLE) {
                target.visibility = VISIBLE
            }
            if (animate && target.alpha < 1f) {
                target
                    .animate()
                    .alpha(1f)
                    .setDuration(FADE_IN_DURATION_MS)
                    .setInterpolator(Interpolators.ALPHA_IN)
                    .withEndAction(null)
                    .start()
            } else {
                target.alpha = 1f
            }
            target.invalidate()
        } else {
            targetVisible = false
            target.animate().cancel()
            if (animate && target.visibility == VISIBLE && target.alpha > 0f) {
                target
                    .animate()
                    .alpha(0f)
                    .setDuration(FADE_OUT_DURATION_MS)
                    .setInterpolator(Interpolators.ALPHA_OUT)
                    .withEndAction {
                        if (!targetVisible) {
                            target.visibility = INVISIBLE
                            if (removeOverlayOnHide && !enabled) {
                                removeOverlayImmediate()
                                visibility = GONE
                            }
                        }
                    }
                    .start()
            } else {
                target.alpha = 0f
                target.visibility = INVISIBLE
                if (removeOverlayOnHide && !enabled) {
                    removeOverlayImmediate()
                    visibility = GONE
                }
            }
        }
    }

    private fun syncFallbackTranslation() {
        var ancestorTy = 0f
        var p = parent
        while (p is View) {
            ancestorTy += p.translationY
            p = p.parent
        }
        val counterTy = -ancestorTy
        if (translationY != counterTy) {
            translationY = counterTy
        }
    }

    private fun invalidateRing() {
        if (overlayAttached) {
            overlayView?.invalidate()
        } else {
            invalidate()
        }
    }

    private fun drawRingAt(canvas: Canvas, cx: Float, cy: Float) {
        val density = resources.displayMetrics.density
        val strokePx = STROKE_DP * density
        val r = ringRadiusPx()

        arcRect.set(cx - r, cy - r, cx + r, cy + r)
        bgPaint.strokeWidth = strokePx
        fgPaint.strokeWidth = strokePx
        bgPaint.color = (baseTint and 0x00FFFFFF) or 0x38000000
        fgPaint.color =
            when {
                charging -> 0xFF34C759.toInt()
                level <= 15 -> 0xFFFF3B30.toInt()
                else -> baseTint
            }

        canvas.drawOval(arcRect, bgPaint)
        canvas.drawArc(arcRect, -90f, 360f * (level / 100f), false, fgPaint)
    }

    override fun onDraw(canvas: Canvas) {
        if (!enabled || overlayAttached) return
        if (!hasCachedCutout && !resolveAndCacheCutout(rootWindowInsets)) return

        // Fallback path when overlay window cannot be attached: convert cached display
        // coordinates into local Canvas coordinates while counteracting ancestor translationY.
        syncFallbackTranslation()
        getLocationOnScreen(screenLoc)
        val cx = cachedDisplayCx - screenLoc[0]
        val cy = cachedDisplayCy - screenLoc[1]
        drawRingAt(canvas, cx, cy)
    }

    private inner class RingOverlayView(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            if (!hasCachedCutout) return
            val lp = overlayLp ?: return
            drawRingAt(canvas, cachedDisplayCx - lp.x, cachedDisplayCy - lp.y)
        }
    }

    private companion object {
        const val STROKE_DP = 2.2f
        const val FADE_IN_DURATION_MS = 180L
        const val FADE_OUT_DURATION_MS = 150L
    }
}

/**
 * Angle-locked horizontal drag along the status bar to adjust screen brightness smoothly
 * without interfering with vertical split Notification / Control Center pull-down gestures.
 */
class YasStatusBarBrightnessController(private val context: Context) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var canceled = false
    private var minBrightness = PowerManager.BRIGHTNESS_MIN
    private var maxBrightness = PowerManager.BRIGHTNESS_MAX
    private var startGamma = 0.5f
    private var lastLinearBrightness = 0.5f
    private var lastHapticStep = -1

    /**
     * Processes a status bar [event] while the shade is collapsed.
     * Returns `true` when this controller owns the horizontal brightness drag.
     */
    fun onTouchEvent(view: View, event: MotionEvent, shadeCollapsed: Boolean): Boolean {
        if (!YasStatusBarPolicy.current.brightnessSlide || !shadeCollapsed) {
            reset()
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                tracking = false
                canceled = false
                refreshBrightnessRange()
                val currentLinear = readLinearBrightness()
                lastLinearBrightness = currentLinear
                startGamma = linearToGammaNorm(currentLinear)
                lastHapticStep = (startGamma * 10f).roundToInt()
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (canceled) return false
                val dx = event.x - downX
                val dy = event.y - downY
                if (!tracking) {
                    if (abs(dy) > touchSlop && abs(dy) * 1.6f >= abs(dx)) {
                        // User is pulling down the shade — yield completely.
                        canceled = true
                        return false
                    }
                    if (abs(dx) > touchSlop * 1.5f && abs(dx) > abs(dy) * 2.0f) {
                        tracking = true
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    } else {
                        return false
                    }
                }
                val span = (view.width * 0.78f).coerceAtLeast(240f)
                val targetGamma = (startGamma + dx / span).coerceIn(0f, 1f)
                val targetLinear = gammaNormToLinear(targetGamma)
                lastLinearBrightness = targetLinear
                applyTemporaryBrightness(targetLinear)
                val step = (targetGamma * 10f).roundToInt()
                if (step != lastHapticStep) {
                    lastHapticStep = step
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                return true
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                val wasTracking = tracking
                if (wasTracking) {
                    commitBrightness(lastLinearBrightness)
                }
                reset()
                return wasTracking
            }
        }
        return false
    }

    /**
     * Returns `true` while a horizontal drag could still lock into brightness control so the
     * modernized Compose shade-forwarding modifier does not hijack the gesture between
     * `1.0 * touchSlop` and `1.5 * touchSlop`.
     */
    fun shouldDeferShadeIntercept(event: MotionEvent, shadeCollapsed: Boolean): Boolean {
        if (!YasStatusBarPolicy.current.brightnessSlide || !shadeCollapsed || canceled) {
            return false
        }
        if (tracking) return true
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val dx = abs(event.x - downX)
        val dy = abs(event.y - downY)
        return dx > dy * 1.6f && dy <= touchSlop
    }

    /** Commits any in-flight brightness change and resets tracking state if canceled mid-gesture. */
    fun finishIfTracking() {
        if (tracking) {
            commitBrightness(lastLinearBrightness)
        }
        reset()
    }

    private fun reset() {
        tracking = false
        canceled = false
    }

    private fun refreshBrightnessRange() {
        val info =
            try {
                context.display?.brightnessInfo
            } catch (_: Throwable) {
                null
            }
        val minVal = info?.brightnessMinimum ?: PowerManager.BRIGHTNESS_MIN
        val maxVal = info?.brightnessMaximum ?: PowerManager.BRIGHTNESS_MAX
        if (!minVal.isNaN() && !maxVal.isNaN() && maxVal > minVal) {
            minBrightness = minVal
            maxBrightness = maxVal
        } else {
            minBrightness = PowerManager.BRIGHTNESS_MIN
            maxBrightness = PowerManager.BRIGHTNESS_MAX
        }
    }

    private fun readLinearBrightness(): Float {
        val infoBrightness =
            try {
                context.display?.brightnessInfo?.brightness ?: Float.NaN
            } catch (_: Throwable) {
                Float.NaN
            }
        if (!infoBrightness.isNaN() && infoBrightness in minBrightness..maxBrightness) {
            return infoBrightness
        }
        val current =
            try {
                displayManager?.getBrightness(context.displayId) ?: -1f
            } catch (_: Throwable) {
                -1f
            }
        if (!current.isNaN() && current in minBrightness..maxBrightness) return current
        val legacy =
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        return (legacy / 255f).coerceIn(minBrightness, maxBrightness)
    }

    /**
     * Exact HLG perceptual brightness curve matching AOSP SettingsLib BrightnessUtils
     * (R=0.5, A=0.17883277, B=0.28466892, C=0.55991073) so status bar slide reaches true 2-nit
     * minimum smoothly without requiring SettingsLibDisplayUtils in strict_deps.
     */
    private fun linearToGammaNorm(linear: Float): Float {
        val range = maxBrightness - minBrightness
        if (range <= 0f) return 0f
        val norm = ((linear.coerceIn(minBrightness, maxBrightness) - minBrightness) / range) * 12f
        val ret =
            if (norm <= 1f) {
                sqrt(norm) * 0.5f
            } else {
                0.17883277f * ln(norm - 0.28466892f) + 0.55991073f
            }
        return ret.coerceIn(0f, 1f)
    }

    private fun gammaNormToLinear(gammaNorm: Float): Float {
        val v = gammaNorm.coerceIn(0f, 1f)
        val norm =
            if (v <= 0.5f) {
                (v / 0.5f) * (v / 0.5f)
            } else {
                exp((v - 0.55991073f) / 0.17883277f) + 0.28466892f
            }
        val t = (norm / 12f).coerceIn(0f, 1f)
        return (minBrightness + (maxBrightness - minBrightness) * t)
            .coerceIn(minBrightness, maxBrightness)
    }

    private fun applyTemporaryBrightness(value: Float) {
        try {
            displayManager?.setTemporaryBrightness(context.displayId, value)
        } catch (_: Throwable) {}
    }

    private fun commitBrightness(value: Float) {
        try {
            displayManager?.setBrightness(context.displayId, value)
        } catch (_: Throwable) {
            try {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    (value * 255f).roundToInt().coerceIn(0, 255),
                )
            } catch (_: Throwable) {}
        }
    }
}
