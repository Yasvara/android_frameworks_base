/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.theme

import android.util.Log
import kotlin.math.abs

/**
 * Off-main JNI bridge from SystemUI to Rust AArch64 NEON128 iOS 27 optical solvers in
 * `libyasvara_theme_jni.so` (`vendor/yasvara/theme-core/core/src/ios27_optics.rs`).
 *
 * Strictly call from `Dispatchers.IO` on wallpaper / depth-matte change events (never per frame).
 */
object YasIos27OpticsJni {
    private const val TAG = "YasIos27OpticsJni"

    /** Exact `DesignLibrary.bin` V2 (`CalistogaGlass`) `AdaptiveGlassHysteresisDarkRangeArray`. */
    const val ADAPTIVE_DARK_RANGE_LOW: Float = 0.70f
    const val ADAPTIVE_DARK_RANGE_HIGH: Float = 0.90f
    /** Exact `DesignLibrary.bin` V2 (`CalistogaGlass`) `AdaptiveGlassHysteresisLightRangeArray`. */
    const val ADAPTIVE_LIGHT_RANGE_LOW: Float = 0.10f
    const val ADAPTIVE_LIGHT_RANGE_HIGH: Float = 0.30f
    /** Stateless midpoint of `[0.70, 0.90]` matching Rust `IOS27_ADAPTIVE_LIGHT_GLASS_THRESHOLD`. */
    const val ADAPTIVE_LIGHT_GLASS_THRESHOLD: Float = 0.80f
    /** Hysteresis dark-to-light threshold (`0.85f`, inside `[0.80, 0.90]` of `[0.70, 0.90]`). */
    const val HYSTERESIS_DARK_TO_LIGHT: Float = 0.85f
    /** Hysteresis light-to-dark threshold (`0.25f`, inside `[0.20, 0.30]` of `[0.10, 0.30]`). */
    const val HYSTERESIS_LIGHT_TO_DARK: Float = 0.25f

    data class LumaResult(
        val meanLuma: Float,
        val useLightGlass: Boolean,
        val specularRimGain: Float,
        val legibilityShadowAlpha: Float,
    )

    data class DepthStretchResult(
        val subjectTopFrac: Float,
        val sfuiWdth: Float,
        val scaleY: Float,
    )

    @Volatile
    private var loaded: Boolean =
        try {
            System.loadLibrary("yasvara_theme_jni")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "libyasvara_theme_jni unavailable; using scalar fallback", t)
            false
        }

    @JvmStatic
    private external fun nativeSolveWallpaperLuma(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        rx: Int,
        ry: Int,
        rw: Int,
        rh: Int,
    ): Long

    @JvmStatic
    private external fun nativeSolveDepthStretch(
        alphaBytes: ByteArray,
        width: Int,
        height: Int,
        clockTopMilli: Int,
        threshold: Int,
    ): Long

    fun solveWallpaperLuma(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        rx: Int,
        ry: Int,
        rw: Int,
        rh: Int,
    ): LumaResult {
        if (loaded && width > 0 && height > 0 && rw > 0 && rh > 0) {
            val packed =
                runCatching { nativeSolveWallpaperLuma(rgbaBytes, width, height, rx, ry, rw, rh) }
                    .getOrDefault(-1L)
            if (packed >= 0L) {
                val meanLuma = (packed and 0xFFFFL).toFloat() / 65535f
                val useLight = ((packed ushr 16) and 1L) != 0L
                val rimGain = ((packed ushr 17) and 0xFFFFL).toFloat() / 65535f
                val shadowA = ((packed ushr 33) and 0xFFFFL).toFloat() / 65535f
                return LumaResult(meanLuma, useLight, rimGain, shadowA)
            }
        }
        return solveWallpaperLumaFallback(rgbaBytes, width, height, rx, ry, rw, rh)
    }

    fun solveDepthStretch(
        alphaBytes: ByteArray,
        width: Int,
        height: Int,
        clockTopFrac: Float = 0.10f,
        threshold: Int = 96,
    ): DepthStretchResult {
        if (loaded && width > 0 && height > 0) {
            val topMilli = (clockTopFrac.coerceIn(0f, 0.5f) * 1000f).toInt()
            val packed =
                runCatching { nativeSolveDepthStretch(alphaBytes, width, height, topMilli, threshold) }
                    .getOrDefault(-1L)
            if (packed >= 0L) {
                val subjectTop = (packed and 0xFFFFL).toFloat() / 65535f
                val wdth = ((packed ushr 16) and 0xFFFFL).toFloat() / 100f
                val scaleY = ((packed ushr 32) and 0xFFFFL).toFloat() / 1000f
                return DepthStretchResult(subjectTop, wdth, scaleY)
            }
        }
        return DepthStretchResult(subjectTopFrac = 1.0f, sfuiWdth = 100.0f, scaleY = 1.0f)
    }

    /**
     * Hysteresis-aware iOS 27.2.1 V2 (`CalistogaGlass`) adaptive glass polarity resolver.
     *
     * Matches `DesignLibrary.bin` `AdaptiveGlassHysteresisDarkRangeArray = [0.70, 0.90]`
     * (`dark_to_light = 0.85f`) and `AdaptiveGlassHysteresisLightRangeArray = [0.10, 0.30]`
     * (`light_to_dark = 0.25f`) to prevent polarity flicker near the midpoint.
     */
    fun resolveAdaptiveGlassHysteresis(meanLuma: Float, prevUseLightGlass: Boolean): Boolean {
        if (!meanLuma.isFinite()) return prevUseLightGlass
        val luma = meanLuma.coerceIn(0f, 1f)
        return if (prevUseLightGlass) {
            luma > HYSTERESIS_LIGHT_TO_DARK
        } else {
            luma >= HYSTERESIS_DARK_TO_LIGHT
        }
    }

    /** Applies V2 adaptive glass hysteresis to an existing [LumaResult] and recalibrates gains. */
    fun applyAdaptiveHysteresis(result: LumaResult, prevUseLightGlass: Boolean): LumaResult {
        val useLight = resolveAdaptiveGlassHysteresis(result.meanLuma, prevUseLightGlass)
        if (useLight == result.useLightGlass) return result
        return calibrateLumaResult(result.meanLuma, useLight)
    }

    private fun calibrateLumaResult(meanLuma: Float, useLightGlass: Boolean): LumaResult {
        val luma = if (meanLuma.isFinite()) meanLuma.coerceIn(0f, 1f) else 0.25f
        val rimGain =
            if (useLightGlass) {
                (0.78f - 0.80f * (luma - ADAPTIVE_LIGHT_GLASS_THRESHOLD)).coerceIn(0.55f, 1.0f)
            } else {
                val midDist = abs((luma - 0.45f) / 0.45f)
                (0.98f - 0.16f * midDist).coerceIn(0.55f, 1.0f)
            }
        val shadowAlpha =
            if (useLightGlass) {
                (0.16f - 0.30f * (luma - ADAPTIVE_LIGHT_GLASS_THRESHOLD)).coerceIn(0.08f, 0.36f)
            } else {
                (0.08f + 0.35f * luma).coerceIn(0.08f, 0.36f)
            }
        return LumaResult(luma, useLightGlass, rimGain, shadowAlpha)
    }

    private fun solveWallpaperLumaFallback(
        rgba: ByteArray,
        w: Int,
        h: Int,
        rx: Int,
        ry: Int,
        rw: Int,
        rh: Int,
    ): LumaResult {
        if (w <= 0 || h <= 0 || rgba.size < w * h * 4) {
            return calibrateLumaResult(0.25f, false)
        }
        val x0 = rx.coerceIn(0, w - 1)
        val y0 = ry.coerceIn(0, h - 1)
        val x1 = (x0 + rw).coerceAtMost(w)
        val y1 = (y0 + rh).coerceAtMost(h)
        if (x1 <= x0 || y1 <= y0) return calibrateLumaResult(0.25f, false)

        var sum = 0L
        var count = 0L
        val stride = w * 4
        for (y in y0 until y1) {
            var p = y * stride + x0 * 4
            val end = y * stride + x1 * 4
            while (p + 3 < end) {
                val r = rgba[p].toInt() and 0xFF
                val g = rgba[p + 1].toInt() and 0xFF
                val b = rgba[p + 2].toInt() and 0xFF
                sum += (54 * r + 183 * g + 19 * b) ushr 8
                count++
                p += 4
            }
        }
        val meanLuma =
            if (count > 0L) (sum.toDouble() / (count.toDouble() * 255.0)).toFloat().coerceIn(0f, 1f)
            else 0.25f
        return calibrateLumaResult(meanLuma, meanLuma >= ADAPTIVE_LIGHT_GLASS_THRESHOLD)
    }
}
