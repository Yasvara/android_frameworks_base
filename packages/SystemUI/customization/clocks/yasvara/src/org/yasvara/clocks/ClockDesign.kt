/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import androidx.annotation.StringRes

/** Everything a face needs to draw one frame. */
class ClockFrame(
    val time: ClockTime,
    /** The reading before the last change of minute, for faces that animate it. */
    val previous: ClockTime?,
    /** Progress of the change from [previous] to [time], 0 to 1. */
    val change: Float,
    val style: ClockStyle,
    val colors: ClockColors,
    /** 0 awake to 1 on the always-on display. */
    val doze: Float,
    val isLarge: Boolean,
    val density: Float,
    /** Continuous horizontal/vertical resize factors from Yasvara Lock Screen Studio. */
    val dynamicScaleX: Float = 1f,
    val dynamicScaleY: Float = 1f,
    /** True when resize should reflow typography/dot grids natively instead of elastic stretch. */
    val dynamicReflow: Boolean = false,
    /** Active clock effect: solid, blend, overlap, gradient, or glass. */
    val clockEffect: String = "solid",
    /** Optional per-pass override used during continuous fill-to-outline AOD cross-morphs. */
    val forceOutline: Boolean? = null,
    /** Original awake/custom palette before AOD desaturation, for colorful designs like Bubble. */
    val awakeColors: ClockColors = colors,
    /** Optional user-picked AOD accent color (`0` = default OLED white / awake harmony). */
    val aodAccentColor: Int = 0,
    /** Screen-space origin and display size of the drawn clock box (for live wallpaper refraction). */
    val screenX: Float = 0f,
    val screenY: Float = 0f,
    val screenWidth: Float = 0f,
    val screenHeight: Float = 0f,
) {
    /** Smoothstepped 0..1 doze progress for 120 Hz continuous AOD morphing. */
    val dozeSmooth: Float
        get() {
            val t = doze.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

    val isDozing get() = doze >= 0.5f

    /** Draws with outlines rather than fills on the always-on display, if the style asks to. */
    val outline get() = forceOutline ?: (isDozing && style.aod == AodLook.OUTLINE)

    /** Continuous fill opacity factor (1 awake -> 0 full AOD in outline mode). */
    val fillAlphaFraction: Float
        get() = if (style.aod == AodLook.OUTLINE) (1f - dozeSmooth).coerceIn(0f, 1f) else 1f

    /** Continuous outline opacity factor (0 awake -> 1 full AOD in outline mode). */
    val outlineAlphaFraction: Float
        get() = if (style.aod == AodLook.OUTLINE) dozeSmooth else 0f

    /** Continuously refined stroke width across doze 0..1 for OLED outline morphs. */
    val aodStrokeWidthPx: Float
        get() = (2.2f - 0.7f * dozeSmooth) * density

    fun withOutline(outlineOverride: Boolean): ClockFrame =
        ClockFrame(
            time = time,
            previous = previous,
            change = change,
            style = style,
            colors = colors,
            doze = doze,
            isLarge = isLarge,
            density = density,
            dynamicScaleX = dynamicScaleX,
            dynamicScaleY = dynamicScaleY,
            dynamicReflow = dynamicReflow,
            clockEffect = clockEffect,
            forceOutline = outlineOverride,
            awakeColors = awakeColors,
            aodAccentColor = aodAccentColor,
            screenX = screenX,
            screenY = screenY,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
        )

    fun withScreenOrigin(x: Float, y: Float, dispW: Float, dispH: Float): ClockFrame =
        ClockFrame(
            time = time,
            previous = previous,
            change = change,
            style = style,
            colors = colors,
            doze = doze,
            isLarge = isLarge,
            density = density,
            dynamicScaleX = dynamicScaleX,
            dynamicScaleY = dynamicScaleY,
            dynamicReflow = dynamicReflow,
            clockEffect = clockEffect,
            forceOutline = forceOutline,
            awakeColors = awakeColors,
            aodAccentColor = aodAccentColor,
            screenX = x,
            screenY = y,
            screenWidth = dispW,
            screenHeight = dispH,
        )

    /** A paint for the time in [typeface], themed and ready for this frame. */
    fun textPaint(
        typeface: Typeface,
        size: Float,
        color: Int = colors.main,
        weight: Float = style.weight ?: 400f,
        width: Float? = null,
    ) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        val look = this@ClockFrame.style
        val thinTarget = weight.coerceAtMost(240f)
        val w =
            if (look.aod == AodLook.THIN) weight + (thinTarget - weight) * dozeSmooth
            else weight
        val baseWidth = width ?: look.width ?: 100f
        val effWidth =
            if (dynamicReflow) (baseWidth * dynamicScaleX).coerceIn(25f, 151f) else baseWidth
        ClockFonts.applyVariation(this, typeface, w, effWidth, look.roundness)
        stroke(this)
    }

    fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        stroke(this)
    }

    /** Applies the gradient colour role across [top]..[bottom] of the face. */
    fun gradient(paint: Paint, top: Float, bottom: Float) {
        if (style.color == ColorRole.GRADIENT && colors.mainEnd != colors.main && doze < 0.99f) {
            paint.shader = LinearGradient(0f, top, 0f, bottom, colors.main, colors.mainEnd, Shader.TileMode.CLAMP)
        }
    }

    private fun stroke(paint: Paint) {
        if (outline) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = aodStrokeWidthPx
        }
    }
}

/**
 * One clock design. A design draws itself on a canvas, which keeps it light (one view per face)
 * and identical everywhere it is drawn: on the lock screen, the always-on display, and in
 * Laras's thumbnails.
 */
abstract class ClockDesign(
    val id: String,
    @StringRes val name: Int,
    @StringRes val description: Int,
) {
    /** Height over width of the large face. */
    abstract val aspect: Float

    /**
     * Where the design's small clock sits and how big it is against the stock small clock,
     * unless the user chooses otherwise. Designs that read as a picture rather than a line of
     * text look best larger and centred.
     */
    open val smallAlign = Align.CENTER
    open val smallScale = 1.5f

    /** True if the design can show seconds, which costs a redraw every second. */
    open val supportsSeconds = false

    /**
     * True for circular/geometric faces (like Bubble, Analog, Ring, Shape) whose geometry should
     * stay true 1:1 circles even when the view carries non-uniform Free Stretch scaleX/scaleY.
     */
    open val preserveCircleAspect = false

    /**
     * True when [drawSmall] draws a horizontal text/compact face filling [smallWidth] x height
     * rather than scaling [drawLarge] at [aspect], so tight selection bounds match 1:1.
     */
    open val usesTextLineSmall = false

    /** Draws the large face into a [width] by [height] box. */
    abstract fun drawLarge(canvas: Canvas, frame: ClockFrame, width: Float, height: Float)

    /** The small face's width for [height], drawn by [drawSmall]. */
    open fun smallWidth(frame: ClockFrame, height: Float): Float = height / aspect

    /**
     * The small face, shown above notifications. Centered horizontally and vertically inside
     * [width] by [height] so swapping clock faces (e.g. Lock -> AOD) never pins narrow designs
     * flush-left inside a wider view box.
     */
    open fun drawSmall(canvas: Canvas, frame: ClockFrame, width: Float, height: Float) {
        val faceHeight = minOf(height, width * aspect)
        val faceWidth = faceHeight / aspect
        canvas.save()
        canvas.translate((width - faceWidth) * 0.5f, (height - faceHeight) * 0.5f)
        drawLarge(canvas, frame, faceWidth, faceHeight)
        canvas.restore()
    }

    /** Width of [text] set by [drawTextLine] in a small face of [height]. */
    protected fun textLineWidth(frame: ClockFrame, height: Float, weight: Float, text: String = frame.time.timeText) =
        frame.textPaint(ClockFonts.flex, height * 0.62f, weight = frame.style.weight ?: weight).measureText(text)

    /** Draws runs of text on one line, each run in its own colour, centred in [width] x [height]. */
    protected fun drawTextLine(
        canvas: Canvas,
        frame: ClockFrame,
        height: Float,
        weight: Float,
        runs: List<Pair<String, Int>>,
        width: Float = 0f,
    ) {
        val paint = frame.textPaint(ClockFonts.flex, height * 0.62f, weight = frame.style.weight ?: weight)
        val metrics = paint.fontMetrics
        val baseline = (height - metrics.descent - metrics.ascent) / 2f
        val totalW = runs.sumOf { paint.measureText(it.first).toDouble() }.toFloat()
        var left = if (width > totalW) (width - totalW) * 0.5f else 0f
        for ((text, color) in runs) {
            paint.color = color
            paint.shader = null
            if (color == frame.colors.main) frame.gradient(paint, 0f, height)
            canvas.drawText(text, left, baseline, paint)
            left += paint.measureText(text)
        }
    }
}
