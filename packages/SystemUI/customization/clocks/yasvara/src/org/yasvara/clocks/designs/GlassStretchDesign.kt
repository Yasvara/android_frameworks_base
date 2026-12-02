/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks.designs

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import org.yasvara.clocks.ClockDesign
import org.yasvara.clocks.ClockFonts
import org.yasvara.clocks.ClockFrame
import org.yasvara.clocks.R

/**
 * Yasvara Liquid Glass Stretch Clock: monumental ultra-condensed numerals rendered with
 * multi-pass optical frosted glass (frosted translucent vertical gradient fill, dual-lobe
 * specular bevel rim, inner refractive highlight, and depth separation shadow). Designed to
 * stretch continuously along Y behind Depth Wallpaper subjects and morph smoothly into a
 * luminous thin OLED outline on Always-On Display.
 */
object GlassStretchDesign :
    ClockDesign("YAS_GLASS_STRETCH", R.string.clock_glass_name, R.string.clock_glass_description) {

    override val smallScale = 1.0f
    override val aspect = 0.96f

    private fun buildFittedPath(
        text: String,
        paint: Paint,
        boxW: Float,
        boxH: Float,
        stretchY: Float,
        outBounds: RectF,
    ): Path {
        val path = Path()
        paint.getTextPath(text, 0, text.length, 0f, 0f, path)
        path.computeBounds(outBounds, true)
        if (outBounds.isEmpty) return path

        val padX = boxW * 0.03f
        val padY = boxH * 0.04f
        val availW = (boxW - padX * 2f).coerceAtLeast(1f)
        val availH = (boxH - padY * 2f).coerceAtLeast(1f)

        // Uniform width fit + continuous monumental vertical pull (1.0x -> 2.45x)
        val sx = availW / outBounds.width()
        val sy = (sx * stretchY).coerceAtMost(availH / outBounds.height())

        val matrix = Matrix().apply {
            postTranslate(-outBounds.centerX(), -outBounds.centerY())
            postScale(sx, sy)
            postTranslate(boxW * 0.5f, boxH * 0.5f)
        }
        path.transform(matrix)
        path.computeBounds(outBounds, true)
        return path
    }

    override fun drawLarge(canvas: Canvas, frame: ClockFrame, width: Float, height: Float) {
        val text = frame.time.hourText.padStart(2, '0') + ":" + frame.time.minuteText
        val d = frame.density
        val weight = (frame.style.weight ?: 700f).coerceIn(300f, 900f)
        val baseWidth = (frame.style.width ?: 34f).coerceIn(25f, 85f)
        val effWidth =
            if (frame.dynamicReflow) (baseWidth * frame.dynamicScaleX).coerceIn(25f, 110f)
            else baseWidth

        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = ClockFonts.flex
            textSize = 240f
            fontVariationSettings = ClockFonts.variation(weight, effWidth, frame.style.roundness)
        }

        // Pull vertically when stretched or by natural tall glass ratio (1.58x default)
        val verticalStretch =
            if (frame.dynamicReflow) (1.55f * frame.dynamicScaleY).coerceIn(1.0f, 3.4f)
            else 1.55f

        val bounds = RectF()
        val path = buildFittedPath(text, basePaint, width, height, verticalStretch, bounds)
        if (bounds.isEmpty) return

        val awake = (1f - frame.doze).coerceIn(0f, 1f)

        // Pass 1 — Ambient depth separation shadow (fades out completely on OLED AOD)
        if (awake > 0.05f) {
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = ColorUtils.setAlphaComponent(Color.BLACK, (44 * awake).toInt())
            }
            canvas.save()
            canvas.translate(0f, 2.8f * d)
            canvas.drawPath(path, shadowPaint)
            canvas.restore()
        }

        // Pass 2 — Frosted translucent liquid-glass vertical gradient fill
        if (awake > 0.02f) {
            val topIce = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(frame.colors.main, Color.WHITE, 0.72f),
                (176 * awake).toInt(),
            )
            val midFrost = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(frame.colors.main, Color.WHITE, 0.36f),
                (122 * awake).toInt(),
            )
            val bottomRefract = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(frame.colors.accent, Color.WHITE, 0.24f),
                (94 * awake).toInt(),
            )
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f,
                    bounds.top,
                    0f,
                    bounds.bottom,
                    intArrayOf(topIce, midFrost, bottomRefract),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawPath(path, fillPaint)
        }

        // Pass 3 — Inner top-left refractive glass sheen clipped inside numerals
        if (awake > 0.15f) {
            val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.15f * d
                color = ColorUtils.setAlphaComponent(Color.WHITE, (180 * awake).toInt())
            }
            canvas.save()
            canvas.clipPath(path)
            canvas.translate(0.7f * d, 1.0f * d)
            canvas.drawPath(path, glintPaint)
            canvas.restore()
        }

        // Pass 4 — Dual-lobe specular bevel rim (morphs smoothly into crisp OLED outline on AOD!)
        val topRim = ColorUtils.setAlphaComponent(Color.WHITE, (238 - (28 * frame.doze)).toInt())
        val midRim = ColorUtils.setAlphaComponent(Color.WHITE, (68 + (120 * frame.doze)).toInt())
        val bottomRim = ColorUtils.setAlphaComponent(
            ColorUtils.blendARGB(frame.colors.accent, Color.WHITE, 0.45f + 0.55f * frame.doze),
            (156 + (54 * frame.doze)).toInt(),
        )
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (1.65f - 0.25f * frame.doze) * d
            shader = LinearGradient(
                bounds.left,
                bounds.top,
                bounds.right,
                bounds.bottom,
                intArrayOf(topRim, midRim, bottomRim),
                floatArrayOf(0f, 0.46f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(path, rimPaint)
    }

    override fun smallWidth(frame: ClockFrame, height: Float): Float = height * 2.15f

    override fun drawSmall(canvas: Canvas, frame: ClockFrame, width: Float, height: Float) {
        // Distinct horizontal compact Liquid Glass face for 2-phase notification mode!
        val text = frame.time.hourText.padStart(2, '0') + ":" + frame.time.minuteText
        val d = frame.density
        val weight = (frame.style.weight ?: 680f).coerceIn(350f, 880f)
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = ClockFonts.flex
            textSize = 180f
            fontVariationSettings = ClockFonts.variation(weight, 62f, frame.style.roundness)
        }
        val bounds = RectF()
        val path = buildFittedPath(text, basePaint, width, height, 1.04f, bounds)
        if (bounds.isEmpty) return

        val awake = (1f - frame.doze).coerceIn(0f, 1f)
        if (awake > 0.04f) {
            val topIce = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(frame.colors.main, Color.WHITE, 0.72f),
                (178 * awake).toInt(),
            )
            val bottomRefract = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(frame.colors.accent, Color.WHITE, 0.28f),
                (104 * awake).toInt(),
            )
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f,
                    bounds.top,
                    0f,
                    bounds.bottom,
                    intArrayOf(topIce, bottomRefract),
                    null,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawPath(path, fillPaint)
        }
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.25f * d
            color = ColorUtils.setAlphaComponent(Color.WHITE, (220 - (24 * frame.doze)).toInt())
        }
        canvas.drawPath(path, rimPaint)
    }
}
