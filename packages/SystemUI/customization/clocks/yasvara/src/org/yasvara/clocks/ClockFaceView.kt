/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.animation.PathInterpolator
import com.android.systemui.plugins.keyguard.ui.clocks.ThemeConfig
import kotlin.math.min

/** Draws one face of a [ClockDesign]: the large one, or the small one above notifications. */
@SuppressLint("ViewConstructor")
class ClockFaceView(
    context: Context,
    val design: ClockDesign,
    private val isLarge: Boolean,
    style: ClockStyle,
) : View(context) {
    var style: ClockStyle = style
        set(value) {
            if (field == value) return
            field = value
            updateColors()
            requestLayout()
        }

    var theme = ThemeConfig(isDarkTheme = true, seedColor = null)
        set(value) {
            field = value
            updateColors()
        }

    /** The base text size SystemUI gives the face; faces scale from it. */
    var fontSizePx: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    var doze = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var dynamicScaleX = 1f
    private var dynamicScaleY = 1f
    private var dynamicReflow = false
    private var clockEffect = "solid"

    /**
     * Applies continuous Studio transform/effect directly inside the clock view so `dynamic`
     * resize reflows variable fonts, dot grids, and liquid-glass numerals cleanly without
     * squashing strokes or turning circles into ovals.
     */
    fun setDynamicTransform(sx: Float, sy: Float, dynamic: Boolean, effect: String) {
        val eff = effect.ifBlank { "solid" }
        if (dynamicScaleX == sx && dynamicScaleY == sy && dynamicReflow == dynamic && clockEffect == eff) {
            return
        }
        val layoutChanged =
            dynamicReflow != dynamic || (dynamic && (dynamicScaleX != sx || dynamicScaleY != sy))
        dynamicScaleX = sx
        dynamicScaleY = sy
        dynamicReflow = dynamic
        clockEffect = eff
        if (layoutChanged) requestLayout()
        invalidate()
    }

    private var colors = ClockColors.resolve(context, theme, style)
    private var time: ClockTime? = null
    private var previous: ClockTime? = null
    private var change = 1f
    private val density = resources.displayMetrics.density

    private val changeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CHANGE_MS
        interpolator = EMPHASIZED
        addUpdateListener {
            change = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** Shows [now]; a new minute animates in faces that animate it, unless on the always-on display. */
    fun setTime(now: ClockTime) {
        val last = time
        time = now
        contentDescription = now.timeText
        val newMinute = last != null && (last.minute != now.minute || last.hour24 != now.hour24)
        if (newMinute && doze < 0.5f && isAttachedToWindow) {
            previous = last
            changeAnimator.start()
        } else if (last == null || last.timeText != now.timeText) {
            changeAnimator.cancel()
            change = 1f
        }
        if (last == null || last.timeText != now.timeText) requestLayout()
        invalidate()
    }

    /** A short pulse, when the device starts charging. */
    fun pulse() {
        if (doze >= 0.5f) return
        animate().cancel()
        animate().scaleX(1.04f).scaleY(1.04f).setDuration(PULSE_MS).withEndAction {
            animate().scaleX(1f).scaleY(1f).setDuration(PULSE_MS).start()
        }.start()
    }

    private fun updateColors() {
        colors = ClockColors.resolve(context, theme, style)
        invalidate()
    }

    private fun frame(): ClockFrame? {
        val now = time ?: return null
        val customAodColor = globalAodAccentColor
        val aod = if (customAodColor != 0) customAodColor else theme.getAodColor(context)
        val effectiveStyle =
            when (globalAodMorph) {
                "outline" -> style.copy(aod = AodLook.OUTLINE)
                "thin" -> style.copy(aod = AodLook.THIN)
                "fade",
                "scale_glide" -> style.copy(aod = AodLook.SAME)
                else -> style
            }
        return ClockFrame(
            now,
            previous,
            change,
            effectiveStyle,
            colors.dozed(doze, aod),
            doze,
            isLarge,
            density,
            dynamicScaleX = dynamicScaleX,
            dynamicScaleY = dynamicScaleY,
            dynamicReflow = dynamicReflow,
            clockEffect = clockEffect,
        )
    }

    private fun effectiveAspect(): Float {
        if (!dynamicReflow) return design.aspect
        val ratio = dynamicScaleY / dynamicScaleX.coerceAtLeast(0.55f)
        return (design.aspect * ratio).coerceIn(0.28f, 2.35f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val frame = frame()
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            resources.displayMetrics.widthPixels
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val maxHeight = if (heightMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            MeasureSpec.getSize(heightMeasureSpec)
        }
        if (!isLarge) {
            val baseH = if (heightMode == MeasureSpec.EXACTLY) maxHeight else smallHeight()
            val height = if (dynamicReflow) (baseH * dynamicScaleY).toInt().coerceAtMost(maxHeight) else baseH
            val width = frame?.let { design.smallWidth(it, height.toFloat()).toInt() } ?: 0
            setMeasuredDimension(min(width, maxWidth), height)
            return
        }
        val aspect = effectiveAspect()
        val box = boxWidth(maxWidth, maxHeight, aspect)
        val width = if (widthMode == MeasureSpec.EXACTLY || style.align != Align.CENTER) maxWidth else box
        setMeasuredDimension(width, (box * aspect).toInt().coerceAtMost(maxHeight))
    }

    /** The large face's width: its natural size, scaled by the user and kept on screen. */
    private fun boxWidth(maxWidth: Int, maxHeight: Int, aspect: Float = effectiveAspect()): Int {
        val base = if (fontSizePx > 0f) fontSizePx * 2.4f else 360f * density
        val widthMult = if (dynamicReflow) style.scale * dynamicScaleX else style.scale
        var width = min(base * widthMult, maxWidth.toFloat())
        if (width * aspect > maxHeight) width = maxHeight / aspect
        return width.toInt().coerceAtLeast(1)
    }

    private fun smallHeight() =
        if (fontSizePx > 0f) (fontSizePx * 1.3f).toInt() else (114 * density).toInt()

    override fun onDraw(canvas: Canvas) {
        val frame = frame() ?: return
        if (!isLarge) {
            design.drawSmall(canvas, frame, width.toFloat(), height.toFloat())
            return
        }
        val aspect = effectiveAspect()
        val box = min(width, boxWidth(width, height, aspect)).toFloat()
        val left = when (style.align) {
            Align.START -> 0f
            Align.CENTER -> (width - box) / 2f
            Align.END -> width - box
        }
        canvas.save()
        if (doze > 0.01f && globalAodMorph == "scale_glide") {
            val glide = 1f - 0.08f * doze
            canvas.scale(glide, glide, width * 0.5f, height * 0.5f)
        }
        canvas.translate(left, 0f)
        design.drawLarge(canvas, frame, box, box * aspect)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        changeAnimator.cancel()
        change = 1f
    }

    companion object {
        @Volatile var globalAodMorph: String = "outline"
        @Volatile var globalAodAccentColor: Int = 0
        private const val CHANGE_MS = 650L
        private const val PULSE_MS = 180L
        private val EMPHASIZED = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}
