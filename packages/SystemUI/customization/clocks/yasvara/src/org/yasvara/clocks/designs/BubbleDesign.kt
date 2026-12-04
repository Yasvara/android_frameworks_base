/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks.designs

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.ColorUtils
import org.yasvara.clocks.ClockDesign
import org.yasvara.clocks.ClockFonts
import org.yasvara.clocks.ClockFrame
import org.yasvara.clocks.R

/**
 * Each digit in its own vibrant colorful bubble — preserving crisp circular geometry and rich
 * harmonious colors across Lock Screen, Small Clock, custom colors, and OLED-safe AOD.
 */
object BubbleDesign : ClockDesign("YAS_BUBBLE", R.string.clock_bubble_name, R.string.clock_bubble_description) {
    override val aspect = 0.3f
    override val preserveCircleAspect = true

    // Flagship playful 4-bubble fallback palette when the wallpaper/theme is monochrome grey.
    private val PLAYFUL_FALLBACK =
        intArrayOf(
            0xFFFF7A90.toInt(), // Coral rose
            0xFFFFB454.toInt(), // Warm apricot
            0xFF5EC8FF.toInt(), // Sky cyan
            0xFFA78BFA.toInt(), // Soft lavender
        )

    private fun resolveBubblePalette(frame: ClockFrame): IntArray {
        val awakePalette = buildHarmony(frame.awakeColors.main, frame.awakeColors.accent)
        if (frame.dozeSmooth <= 0.005f || frame.aodAccentColor == 0) {
            return awakePalette
        }
        val aodPalette = buildHarmony(frame.aodAccentColor, shiftHue(frame.aodAccentColor, 145f))
        val t = frame.dozeSmooth
        return IntArray(4) { i -> ColorUtils.blendARGB(awakePalette[i], aodPalette[i], t) }
    }

    private fun buildHarmony(primary: Int, secondary: Int): IntArray {
        val pHsv = FloatArray(3)
        val sHsv = FloatArray(3)
        Color.colorToHSV(primary, pHsv)
        Color.colorToHSV(secondary, sHsv)
        if (pHsv[1] < 0.16f && sHsv[1] < 0.16f) {
            return PLAYFUL_FALLBACK
        }
        val baseHue = if (pHsv[1] >= 0.16f) pHsv[0] else sHsv[0]
        val baseSat = maxOf(pHsv[1], sHsv[1]).coerceIn(0.54f, 0.88f)
        val secHue =
            if (sHsv[1] >= 0.16f && hueDistance(baseHue, sHsv[0]) >= 28f) sHsv[0]
            else (baseHue + 148f) % 360f
        return intArrayOf(
            Color.HSVToColor(floatArrayOf(baseHue, baseSat, 0.90f)),
            Color.HSVToColor(floatArrayOf((baseHue + 28f) % 360f, (baseSat * 0.94f).coerceIn(0.50f, 0.88f), 0.93f)),
            Color.HSVToColor(floatArrayOf(secHue, (baseSat * 1.04f).coerceIn(0.58f, 0.92f), 0.90f)),
            Color.HSVToColor(floatArrayOf((secHue + 34f) % 360f, (baseSat * 0.96f).coerceIn(0.52f, 0.90f), 0.94f)),
        )
    }

    private fun shiftHue(color: Int, deltaDeg: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        if (hsv[1] < 0.16f) return color
        hsv[0] = (hsv[0] + deltaDeg + 360f) % 360f
        return Color.HSVToColor(hsv)
    }

    private fun hueDistance(a: Float, b: Float): Float {
        val d = kotlin.math.abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    override fun drawLarge(canvas: Canvas, frame: ClockFrame, width: Float, height: Float) {
        val gap = width * 0.03f
        val diameter = minOf((width - 5f * gap) / 4f, height)
        val radius = diameter / 2f
        if (radius <= 0.5f) return

        val totalW = 4f * diameter + 4f * gap
        var left = (width - totalW) * 0.5f
        val cy = height * 0.5f
        val palette = resolveBubblePalette(frame)
        val smooth = frame.dozeSmooth
        val isOutlineAod = frame.outline || (frame.style.aod == org.yasvara.clocks.AodLook.OUTLINE && smooth > 0.01f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val text =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = radius * 1.18f
                style = Paint.Style.FILL
                val baseWeight = frame.style.weight ?: 740f
                val w =
                    if (frame.style.aod == org.yasvara.clocks.AodLook.THIN) {
                        baseWeight + (baseWeight.coerceAtMost(320f) - baseWeight) * smooth
                    } else {
                        baseWeight
                    }
                ClockFonts.applyVariation(
                    this,
                    ClockFonts.flex,
                    w,
                    frame.style.width ?: 100f,
                    frame.style.roundness,
                )
            }

        for ((i, digit) in frame.time.digits.withIndex()) {
            val bubbleColor = palette[i.coerceIn(0, 3)]
            val cx = left + radius

            // Continuous Lock Screen -> OLED-safe colorful AOD transition (bubbles never vanish!)
            val fillAlpha: Int
            val rimAlpha: Int
            val rimStrokePx: Float
            if (isOutlineAod && frame.forceOutline != false) {
                val outlineT = if (frame.forceOutline == true) 1f else smooth
                // Lock: 255 solid colorful bubble -> AOD: soft 20% tinted glass interior + glowing colored ring
                fillAlpha = (255f - 205f * outlineT).toInt().coerceIn(48, 255)
                rimAlpha = (72f + 183f * outlineT).toInt().coerceIn(72, 255)
                rimStrokePx = (1.3f + 1.3f * outlineT) * frame.density
            } else {
                // Non-outline AOD: OLED-safe rich vibrant colorful bubble with luminous colored rim
                fillAlpha = (255f - 78f * smooth).toInt().coerceIn(175, 255)
                rimAlpha = (64f + 176f * smooth).toInt().coerceIn(64, 240)
                rimStrokePx = (1.2f + 0.7f * smooth) * frame.density
            }

            fillPaint.color = ColorUtils.setAlphaComponent(bubbleColor, fillAlpha)
            canvas.drawCircle(cx, cy, radius, fillPaint)

            val rimColor =
                if (smooth > 0.15f) ColorUtils.blendARGB(bubbleColor, Color.WHITE, 0.22f)
                else Color.WHITE
            rimPaint.color = ColorUtils.setAlphaComponent(rimColor, rimAlpha)
            rimPaint.strokeWidth = rimStrokePx
            canvas.drawCircle(cx, cy, (radius - rimStrokePx * 0.5f).coerceAtLeast(1f), rimPaint)

            // High-contrast readable numeral on both vibrant awake bubbles and dark OLED AOD rings
            val awakeInk =
                if (ColorUtils.calculateLuminance(bubbleColor) > 0.38) 0xFF16141C.toInt()
                else Color.WHITE
            val aodInk =
                if (isOutlineAod && frame.forceOutline != false) {
                    ColorUtils.blendARGB(bubbleColor, Color.WHITE, 0.76f)
                } else {
                    awakeInk
                }
            text.color =
                if (smooth <= 0.005f) awakeInk
                else ColorUtils.blendARGB(awakeInk, aodInk, smooth)

            canvas.drawCentered(digit.toString(), cx, cy, text)
            left += diameter + gap + if (i == 1) gap * 2f else 0f
        }
    }
}
