/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.statusbar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.DarkIconDispatcher
import com.android.systemui.yasvara.theme.YasStatusBarProConfig
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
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
 * Strictly zero overhead when OFF or screen OFF.
 */
class YasTrafficView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs), DarkIconDispatcher.DarkReceiver {

    private val handler = Handler(Looper.getMainLooper())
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
    private var lastRx: Long = -1L
    private var lastTx: Long = -1L
    private var lastTimeMs: Long = 0L
    private val fmtBuf = StringBuilder(32)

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

    private val tick =
        object : Runnable {
            override fun run() {
                if (!running) return
                sampleNow()
                handler.postDelayed(this, intervalMs)
            }
        }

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
                lastRx = TrafficStats.getTotalRxBytes()
                lastTx = TrafficStats.getTotalTxBytes()
                lastTimeMs = SystemClock.elapsedRealtime()
                // Show immediately instead of leaving blank until next tick!
                renderRates(0L, 0L)
                handler.removeCallbacks(tick)
                handler.postDelayed(tick, intervalMs)
            } else {
                sampleNow()
            }
        } else {
            stopLoop()
            visibility = GONE
        }
    }

    private fun stopLoop() {
        running = false
        handler.removeCallbacks(tick)
    }

    private fun sampleNow() {
        val now = SystemClock.elapsedRealtime()
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        val dtMs = (now - lastTimeMs).coerceAtLeast(250L)
        val rxRate = if (rx >= 0 && lastRx >= 0 && rx >= lastRx) ((rx - lastRx) * 1000L) / dtMs else 0L
        val txRate = if (tx >= 0 && lastTx >= 0 && tx >= lastTx) ((tx - lastTx) * 1000L) / dtMs else 0L
        lastRx = rx
        lastTx = tx
        lastTimeMs = now
        renderRates(rxRate, txRate)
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
 * Shows real-time total device power consumption continuously while enabled & screen ON;
 * strictly zero overhead when disabled or screen OFF.
 */
class YasChargingWattView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs), DarkIconDispatcher.DarkReceiver {

    private val handler = Handler(Looper.getMainLooper())
    private val batteryManager = context.getSystemService(BatteryManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private var enabled = false
    private var charging = false
    private var voltageMv = 4000
    private var screenOn = true
    private var running = false
    private var receiverRegistered = false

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
                        val mv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
                        if (mv > 1000) voltageMv = mv
                        if (running) updateWatt()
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

    private val tick =
        object : Runnable {
            override fun run() {
                if (!running) return
                updateWatt()
                handler.postDelayed(this, 1500L)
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
                updateWatt()
                handler.removeCallbacks(tick)
                handler.postDelayed(tick, 1500L)
            }
        } else {
            stopLoop()
            visibility = GONE
        }
    }

    private fun stopLoop() {
        running = false
        handler.removeCallbacks(tick)
    }

    private fun updateWatt() {
        val ua = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        val mv = voltageMv.coerceAtLeast(3000).toLong()
        val watts = (abs(ua.toLong()) * mv) / 1_000_000_000f
        val formatted = if (watts >= 10f) "%.1fW".format(watts) else "%.1fW".format(watts)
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
 * Zero overhead (`GONE`, no receiver) when `cutoutRing == false`.
 */
class YasCutoutRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs), DarkIconDispatcher.DarkReceiver {

    private var enabled = false
    private var level = 100
    private var charging = false
    private var baseTint = Color.WHITE
    private var receiverRegistered = false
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
                    enabled = cfg.cutoutRing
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
        if (enabled) invalidate()
    }

    private fun syncState() {
        val active = enabled && isAttachedToWindow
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
        if (!enabled) return
        val cutout = rootWindowInsets?.displayCutout ?: return
        val topRect = cutout.boundingRectTop
        if (topRect.isEmpty) return

        val density = resources.displayMetrics.density
        val strokePx = 2.2f * density
        val pad = strokePx * 0.6f + 1.5f * density
        val cx = topRect.exactCenterX()
        val cy = topRect.exactCenterY()
        val r = min(topRect.width(), topRect.height()) * 0.5f + pad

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
    private var startBrightness = 0.5f
    private var lastBrightness = 0.5f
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
                startBrightness = readNormalizedBrightness()
                lastBrightness = startBrightness
                lastHapticStep = (startBrightness * 10f).roundToInt()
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
                val target = (startBrightness + dx / span).coerceIn(0.02f, 1.0f)
                lastBrightness = target
                applyTemporaryBrightness(target)
                val step = (target * 10f).roundToInt()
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
                    commitBrightness(lastBrightness)
                }
                reset()
                return wasTracking
            }
        }
        return false
    }

    private fun reset() {
        tracking = false
        canceled = false
    }

    private fun readNormalizedBrightness(): Float {
        val current =
            try {
                displayManager?.getBrightness(context.displayId) ?: -1f
            } catch (_: Throwable) {
                -1f
            }
        if (current in 0f..1f) return current
        val legacy =
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        return (legacy / 255f).coerceIn(0.02f, 1.0f)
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
                    (value * 255f).roundToInt().coerceIn(5, 255),
                )
            } catch (_: Throwable) {}
        }
    }
}
