/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader

/**
 * Zero-allocation Android View renderer for ColorOS 16 full AGSL Liquid Glass (`RuntimeShader` +
 * `Paint`), mirroring [ColorOsAgslLiquidGlass.SHADER_SOURCE] from `YasGlassPrimitives.kt` with
 * independent top/bottom corner radii (`uTopRadius`, `uBottomRadius`) and premultiplied opacity
 * (`uOpacity`) for View-based notification cards, expanded groups, and the Clear-All pill.
 */
class ColorOsAgslViewRenderer {
    private var shader: RuntimeShader? = null
    private var paint: Paint? = null
    private var shaderInitFailed = false

    private fun ensurePaint(): Pair<RuntimeShader, Paint>? {
        if (shaderInitFailed) return null
        val s = shader
        val p = paint
        if (s != null && p != null) return s to p
        val created = runCatching { RuntimeShader(SHADER_SOURCE) }.getOrNull()
        if (created == null) {
            shaderInitFailed = true
            return null
        }
        val createdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = created }
        shader = created
        paint = createdPaint
        return created to createdPaint
    }

    fun draw(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        topRadius: Float,
        bottomRadius: Float,
        opacity: Float,
        isDark: Boolean,
        hasBlur: Boolean,
        density: Float,
    ) {
        if (!canvas.isHardwareAccelerated) return
        if (
            !left.isFinite() ||
                !top.isFinite() ||
                !right.isFinite() ||
                !bottom.isFinite() ||
                !topRadius.isFinite() ||
                !bottomRadius.isFinite() ||
                !opacity.isFinite() ||
                !density.isFinite()
        ) {
            return
        }
        val w = right - left
        val h = bottom - top
        val clampedOpacity = opacity.coerceIn(0f, 1f)
        if (w <= 0f || h <= 0f || clampedOpacity <= 0.001f) return

        val (rtShader, rtPaint) = ensurePaint() ?: return
        val maxR = minOf(w, h) * 0.5f
        val safeTopR = topRadius.coerceIn(0f, maxR)
        val safeBottomR = bottomRadius.coerceIn(0f, maxR)
        val strokePx = maxOf(1f, 1.05f * density.coerceAtLeast(1f))

        val fillColor =
            if (isDark) {
                if (hasBlur) ColorOsMixColorTokens.InactiveLuminosityDark
                else ColorOsAgslLiquidGlass.FallbackInactiveDark
            } else {
                if (hasBlur) ColorOsMixColorTokens.InactiveColorDodgeLight
                else ColorOsAgslLiquidGlass.FallbackInactiveLight
            }
        val rimColor =
            if (isDark) ColorOsAgslLiquidGlass.RimColorInactiveDark
            else ColorOsAgslLiquidGlass.RimColorInactiveLight
        val alphaNear =
            if (isDark) ColorOsAgslLiquidGlass.ALPHA_NEAR_INACTIVE_DARK
            else ColorOsAgslLiquidGlass.ALPHA_NEAR_INACTIVE_LIGHT
        val alphaFar =
            if (isDark) ColorOsAgslLiquidGlass.ALPHA_FAR_INACTIVE_DARK
            else ColorOsAgslLiquidGlass.ALPHA_FAR_INACTIVE_LIGHT
        val sheenStrength = if (isDark) 0.10f else 0.16f
        val blurLift = if (hasBlur) 0.04f else 0.0f

        rtShader.setFloatUniform("uSize", w, h)
        rtShader.setFloatUniform("uTopRadius", safeTopR)
        rtShader.setFloatUniform("uBottomRadius", safeBottomR)
        rtShader.setFloatUniform("uStrokeWidth", strokePx)
        rtShader.setFloatUniform(
            "uFillColor",
            fillColor.red,
            fillColor.green,
            fillColor.blue,
            fillColor.alpha,
        )
        rtShader.setFloatUniform(
            "uRimColor",
            rimColor.red,
            rimColor.green,
            rimColor.blue,
            rimColor.alpha,
        )
        rtShader.setFloatUniform("uAlphaNear", alphaNear)
        rtShader.setFloatUniform("uAlphaFar", alphaFar)
        rtShader.setFloatUniform("uSheenStrength", sheenStrength)
        rtShader.setFloatUniform("uBlurLift", blurLift)
        rtShader.setFloatUniform("uOpacity", clampedOpacity)

        val saveCount = canvas.save()
        canvas.translate(left, top)
        canvas.drawRect(0f, 0f, w, h, rtPaint)
        canvas.restoreToCount(saveCount)
    }

    companion object {
        private const val SHADER_SOURCE: String =
            """
            uniform float2 uSize;
            uniform float uTopRadius;
            uniform float uBottomRadius;
            uniform float uStrokeWidth;
            uniform float4 uFillColor;
            uniform float4 uRimColor;
            uniform float uAlphaNear;
            uniform float uAlphaFar;
            uniform float uSheenStrength;
            uniform float uBlurLift;
            uniform float uOpacity;

            float sdRoundedBox(float2 p, float2 b, float r) {
                float2 q = abs(p) - b + float2(r);
                return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
            }

            half4 main(float2 fragCoord) {
                float2 safeSize = max(uSize, float2(1.0));
                float2 halfSize = safeSize * 0.5;
                float2 p = fragCoord - halfSize;
                float rawR = (p.y < 0.0) ? uTopRadius : uBottomRadius;
                float r = min(rawR, min(halfSize.x, halfSize.y));
                float d = sdRoundedBox(p, halfSize, r);

                float insideMask = 1.0 - smoothstep(-0.75, 0.75, d);
                if (insideMask <= 0.001) {
                    return half4(0.0);
                }

                float2 uv = clamp(fragCoord / safeSize, 0.0, 1.0);

                // Stage 1: Frosted depth gradient + LUMINOSITY/DODGE_BG calibrated optical tint
                float topSheen = pow(clamp(1.0 - uv.y, 0.0, 1.0), 2.4);
                float diagSheen = pow(clamp(1.0 - (uv.x * 0.45 + uv.y * 0.55), 0.0, 1.0), 2.0);
                float sheen = (topSheen * 0.65 + diagSheen * 0.35) * uSheenStrength;
                float depthGrad = mix(1.04, 0.94, uv.y);

                float3 fillRgb = clamp(uFillColor.rgb * depthGrad + float3(sheen), 0.0, 1.0);
                float fillAlpha = clamp(uFillColor.a + sheen * 0.55, 0.0, 1.0);

                // Subtle white backdrop lift matching Compose colorOsAgslGlassSurface
                float liftA = uBlurLift * insideMask;
                float fillA = fillAlpha * insideMask;
                float3 fillPremul = fillRgb * fillA + float3(liftA) * (1.0 - fillA);
                float baseA = fillA + liftA * (1.0 - fillA);

                // Stage 2: ColorOS 16 GradientStrokeEffect dual-pole 135°/315° powVal=10 specular rim
                float strokeW = max(uStrokeWidth, 1.0);
                float borderBand = insideMask * smoothstep(-strokeW - 0.75, -strokeW + 0.5, d);

                float2 normPos = p / max(halfSize, float2(1.0));
                float2 dir = normPos / max(length(normPos), 0.0001);
                float2 lightDir135 = float2(-0.70710678, -0.70710678);
                float dDot = dot(dir, lightDir135);
                float poleFactor = pow(abs(dDot), 10.0);
                float poleAlpha = dDot >= 0.0 ? uAlphaNear : uAlphaFar;

                float rimIntensity = clamp(0.14 + poleFactor * 0.86, 0.0, 1.0);
                float rimAlpha = clamp(uRimColor.a * poleAlpha * rimIntensity * borderBand, 0.0, 1.0);

                float3 rimPremul = uRimColor.rgb * rimAlpha;
                float3 outRgb = (rimPremul + fillPremul * (1.0 - rimAlpha)) * uOpacity;
                float outA = (rimAlpha + baseA * (1.0 - rimAlpha)) * uOpacity;
                return half4(outRgb, outA);
            }
            """
    }
}
