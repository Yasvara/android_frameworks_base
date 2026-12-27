/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Shared read-only lockscreen wallpaper backdrop + NEON128 optics snapshot consumed by
 * [org.yasvara.clocks.designs.Ios27GlassClockDesign], Lock Screen AGSL glass discs, Passcode
 * Bouncer frosted backdrop, and Left-Swipe Cover Sheet curtain.
 *
 * Updated strictly off-main (`Dispatchers.IO`) when the lockscreen wallpaper or depth matte
 * changes (never per frame). Safe to leave `null` in Laras thumbnail previews, where the clock
 * automatically falls back to a studio translucent crystal gradient.
 */
object Ios27ClockBackdrop {
    data class Snapshot(
        val bitmap: Bitmap,
        val shader: BitmapShader,
        val width: Int,
        val height: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val clockMeanLuma: Float = 0.28f,
        val useLightGlass: Boolean = false,
        val specularRimGain: Float = 0.88f,
        val legibilityShadowAlpha: Float = 0.20f,
        val depthSubjectTopFrac: Float = 1.0f,
        val depthSfuiWdth: Float = 100.0f,
        val depthScaleY: Float = 1.0f,
        val subjectBitmap: Bitmap? = null,
        val subjectBounds: RectF? = null,
        val passcodeBlurBitmap: Bitmap? = null,
        val passcodeBlurShader: BitmapShader? = null,
        val passcodeBlurWidth: Int = 0,
        val passcodeBlurHeight: Int = 0,
        val clockBlurBitmap: Bitmap? = null,
        val clockBlurShader: BitmapShader? = null,
        val clockBlurWidth: Int = 0,
        val clockBlurHeight: Int = 0,
    )

    @Volatile
    var snapshot: Snapshot? = null
        private set

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun update(newSnapshot: Snapshot?) {
        snapshot = newSnapshot
        for (cb in listeners) {
            cb()
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }
}

/**
 * Allocation-free 2-pass exact Felzenszwalb-Huttenlocher Euclidean Distance Transform + Scharr
 * gradient normal map baker matching Apple QuartzCore's `sdf_gen_field_lpf` +
 * `sdf_gen_gradients_lpf` output (`R = d_in_norm`, `G = nx*0.5+0.5`, `B = ny*0.5+0.5`, `A = cov`).
 *
 * Rebuilt ONLY when `(text, weight, width, aspect)` changes (~once per minute, < 0.6 ms at
 * 256×128); 0 CPU work and 0 allocations on steady 120 Hz frames.
 */
internal class Ios27GlyphSdfCache(
    val texWidth: Int = 256,
    val texHeight: Int = 128,
    val maxBevelTexels: Float = 16.0f,
) {
    private var lastKey: Long = Long.MIN_VALUE
    private var lastText: String = ""

    private val maskBitmap: Bitmap =
        Bitmap.createBitmap(texWidth, texHeight, Bitmap.Config.ARGB_8888)
    private val maskCanvas: Canvas = Canvas(maskBitmap)
    private val maskPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val sdfBitmap: Bitmap =
        Bitmap.createBitmap(texWidth, texHeight, Bitmap.Config.ARGB_8888)
    val shader: BitmapShader =
        BitmapShader(sdfBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)

    // Pre-allocated scratch arrays (zero heap churn across minute ticks).
    private val nPixels = texWidth * texHeight
    private val maskPixels = IntArray(nPixels)
    private val outPixels = IntArray(nPixels)
    private val distSq = FloatArray(nPixels)
    private val distField = FloatArray(nPixels)
    private val maxDim = maxOf(texWidth, texHeight)
    private val fBuf = FloatArray(maxDim)
    private val dBuf = FloatArray(maxDim)
    private val vBuf = IntArray(maxDim)
    private val zBuf = FloatArray(maxDim + 1)
    private val scratchPath = Path()
    private val scratchMat = Matrix()

    /**
     * Ensures [shader] holds the exact baked SDF+Normal map for [glyphPath] in `[0..boxW]×[0..boxH]`.
     */
    fun ensureBaked(
        text: String,
        weightBucket: Int,
        widthBucket: Int,
        aspectBucket: Int,
        glyphPath: Path,
        boxW: Float,
        boxH: Float,
    ): BitmapShader {
        val key =
            (weightBucket.toLong() and 0xFFFFL) or
                ((widthBucket.toLong() and 0xFFFFL) shl 16) or
                ((aspectBucket.toLong() and 0xFFFFL) shl 32)
        if (key == lastKey && text == lastText) return shader

        lastKey = key
        lastText = text

        // 1. Rasterize anti-aliased glyph path into texWidth x texHeight mask.
        maskCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        scratchPath.set(glyphPath)
        scratchMat.reset()
        scratchMat.setScale(texWidth / boxW.coerceAtLeast(1f), texHeight / boxH.coerceAtLeast(1f))
        scratchPath.transform(scratchMat)
        maskCanvas.drawPath(scratchPath, maskPaint)
        maskBitmap.getPixels(maskPixels, 0, texWidth, 0, 0, texWidth, texHeight)

        // 2. Initialize interior EDT seeds: outside pixels (alpha < 128) = 0, inside = INF.
        val inf = 1e9f
        for (i in 0 until nPixels) {
            val a = (maskPixels[i] ushr 24) and 0xFF
            distSq[i] = if (a >= 128) inf else 0f
        }

        // 3. Exact 2D Felzenszwalb-Huttenlocher squared EDT (1D along columns, then 1D along rows).
        for (x in 0 until texWidth) {
            for (y in 0 until texHeight) {
                fBuf[y] = distSq[y * texWidth + x]
            }
            edt1d(fBuf, dBuf, texHeight)
            for (y in 0 until texHeight) {
                distSq[y * texWidth + x] = dBuf[y]
            }
        }
        for (y in 0 until texHeight) {
            val rowOff = y * texWidth
            for (x in 0 until texWidth) {
                fBuf[x] = distSq[rowOff + x]
            }
            edt1d(fBuf, dBuf, texWidth)
            for (x in 0 until texWidth) {
                // Sub-pixel edge refinement using AA coverage (matching Apple sdf_gen_field_lpf)
                val cov = ((maskPixels[rowOff + x] ushr 24) and 0xFF) * (1f / 255f)
                val raw = sqrt(dBuf[x].coerceAtLeast(0f))
                distField[rowOff + x] = if (cov >= 0.5f) (raw + cov - 0.5f).coerceAtLeast(0f) else 0f
            }
        }

        // 4. Pack (R = d_in_norm, G = nx*0.5+0.5, B = ny*0.5+0.5, A = coverage).
        // Outward normal points from higher interior distance toward 0 edge: N = -normalize(grad(d_in)).
        val invMaxDist = 1f / maxBevelTexels
        for (y in 0 until texHeight) {
            val yM = (y - 1).coerceAtLeast(0)
            val yP = (y + 1).coerceAtMost(texHeight - 1)
            val row = y * texWidth
            val rowM = yM * texWidth
            val rowP = yP * texWidth
            for (x in 0 until texWidth) {
                val xM = (x - 1).coerceAtLeast(0)
                val xP = (x + 1).coerceAtMost(texWidth - 1)
                val covByte = (maskPixels[row + x] ushr 24) and 0xFF
                val dIn = distField[row + x]

                // 3x3 Scharr gradient for silky-smooth anti-aliased bevel normals
                val gx =
                    3f * (distField[rowM + xP] - distField[rowM + xM]) +
                        10f * (distField[row + xP] - distField[row + xM]) +
                        3f * (distField[rowP + xP] - distField[rowP + xM])
                val gy =
                    3f * (distField[rowP + xM] - distField[rowM + xM]) +
                        10f * (distField[rowP + x] - distField[rowM + x]) +
                        3f * (distField[rowP + xP] - distField[rowM + xP])

                // Outward normal = -grad(d_in)
                var nx = -gx
                var ny = -gy
                val len = sqrt(nx * nx + ny * ny)
                if (len > 1e-4f) {
                    val invL = 1f / len
                    nx *= invL
                    ny *= invL
                } else {
                    nx = 0f
                    ny = -1f
                }

                val rByte = (dIn * invMaxDist * 255f + 0.5f).toInt().coerceIn(0, 255)
                val gByte = ((nx * 0.5f + 0.5f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val bByte = ((ny * 0.5f + 0.5f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                outPixels[row + x] = (covByte shl 24) or (rByte shl 16) or (gByte shl 8) or bByte
            }
        }
        sdfBitmap.setPixels(outPixels, 0, texWidth, 0, 0, texWidth, texHeight)
        return shader
    }

    /** 1D squared Euclidean distance transform via lower envelope of parabolas (linear O(n)). */
    private fun edt1d(f: FloatArray, d: FloatArray, n: Int) {
        var k = 0
        vBuf[0] = 0
        zBuf[0] = Float.NEGATIVE_INFINITY
        zBuf[1] = Float.POSITIVE_INFINITY
        for (q in 1 until n) {
            val fq = f[q]
            var s = ((fq + q * q) - (f[vBuf[k]] + vBuf[k] * vBuf[k])) / (2f * (q - vBuf[k]))
            while (s <= zBuf[k]) {
                k--
                s = ((fq + q * q) - (f[vBuf[k]] + vBuf[k] * vBuf[k])) / (2f * (q - vBuf[k]))
            }
            k++
            vBuf[k] = q
            zBuf[k] = s
            zBuf[k + 1] = Float.POSITIVE_INFINITY
        }
        k = 0
        for (q in 0 until n) {
            while (zBuf[k + 1] < q) k++
            val dx = (q - vBuf[k]).toFloat()
            d[q] = dx * dx + f[vBuf[k]]
        }
    }
}
