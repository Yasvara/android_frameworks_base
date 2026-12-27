/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.graphics.RuntimeShader
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * ColorOS 16 translucent frosted liquid-glass surface tint tokens for Active/Inactive Light and
 * Dark themes, diagonal top-left-to-bottom-right specular rim highlights (`GradientStrokeShader`),
 * and top-down inner glow sheen (`MixColorTileInnerShadowAdapter`).
 */
object ColorOsMixColorTokens {
    val ActiveLuminosityLight: Color = Color.White.copy(alpha = 0.88f)
    val ActiveColorDodgeDark: Color = Color.White.copy(alpha = 0.14f)

    val InactiveLuminosityDark: Color = Color(0x3B121622)
    val InactiveColorDodgeLight: Color = Color(0x2E181E2C)

    val SpecularRimActive: Color = Color(0x99FFFFFF)
    val SpecularRimInactive: Color = Color(0x80FFFFFF)

    private val SpecularRimBrushActive: Brush =
        Brush.linearGradient(
            0.00f to Color(0x99FFFFFF),
            0.30f to Color(0x24FFFFFF),
            0.50f to Color(0x08FFFFFF),
            0.70f to Color(0x24FFFFFF),
            1.00f to Color(0x99FFFFFF),
            start = Offset.Zero,
            end = Offset.Infinite,
        )

    private val SpecularRimBrushInactive: Brush =
        Brush.linearGradient(
            0.00f to Color(0x80FFFFFF),
            0.26f to Color(0x1EFFFFFF),
            0.50f to Color(0x05FFFFFF),
            0.76f to Color(0x22FFFFFF),
            1.00f to Color(0x73FFFFFF),
            start = Offset.Zero,
            end = Offset.Infinite,
        )

    fun specularRimBrush(isActive: Boolean): Brush =
        if (isActive) SpecularRimBrushActive else SpecularRimBrushInactive
}

/**
 * ColorOS 16 AGSL [RuntimeShader] rendering the 2-stage liquid-glass optical fill +
 * `GradientStrokeEffect` dual-pole 135°/315° (`powVal = 10`) specular rim in a single GPU pass.
 */
object ColorOsAgslLiquidGlass {
    internal val OverlayLiftColor: Color = Color(0x24FFFFFF)
    internal val FallbackInactiveDark: Color = Color(0x4A141824)
    internal val FallbackInactiveLight: Color = Color(0x42FFFFFF)

    internal val RimColorInactiveDark: Color = Color(0xA5FFFFFF)
    internal val RimColorInactiveLight: Color = Color(0xD8FFFFFF)
    internal val RimColorActive: Color = Color(0xC4FFFFFF)

    internal const val ALPHA_NEAR_INACTIVE_DARK: Float = 0.35f
    internal const val ALPHA_FAR_INACTIVE_DARK: Float = 0.40f
    internal const val ALPHA_NEAR_INACTIVE_LIGHT: Float = 0.25f
    internal const val ALPHA_FAR_INACTIVE_LIGHT: Float = 0.60f
    internal const val ALPHA_NEAR_ACTIVE: Float = 0.50f
    internal const val ALPHA_FAR_ACTIVE: Float = 0.50f

    internal const val SHADER_SOURCE: String = """
        uniform float2 uSize;
        uniform float uRadius;
        uniform float uStrokeWidth;
        uniform float4 uFillColor;
        uniform float4 uRimColor;
        uniform float uAlphaNear;
        uniform float uAlphaFar;
        uniform float uSheenStrength;

        float sdRoundedBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
        }

        half4 main(float2 fragCoord) {
            float2 safeSize = max(uSize, float2(1.0));
            float2 halfSize = safeSize * 0.5;
            float r = min(uRadius, min(halfSize.x, halfSize.y));
            float2 p = fragCoord - halfSize;
            float d = sdRoundedBox(p, halfSize, r);

            float insideMask = 1.0 - smoothstep(-0.75, 0.75, d);
            if (insideMask <= 0.001) {
                return half4(0.0);
            }

            float2 uv = clamp(fragCoord / safeSize, 0.0, 1.0);

            float topSheen = pow(clamp(1.0 - uv.y, 0.0, 1.0), 2.4);
            float diagSheen = pow(clamp(1.0 - (uv.x * 0.45 + uv.y * 0.55), 0.0, 1.0), 2.0);
            float sheen = (topSheen * 0.65 + diagSheen * 0.35) * uSheenStrength;
            float depthGrad = mix(1.04, 0.94, uv.y);

            float3 fillRgb = clamp(uFillColor.rgb * depthGrad + float3(sheen), 0.0, 1.0);
            float fillAlpha = clamp(uFillColor.a + sheen * 0.55, 0.0, 1.0);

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

            float fillA = fillAlpha * insideMask;
            float3 fillPremul = fillRgb * fillA;
            float3 rimPremul = uRimColor.rgb * rimAlpha;

            float3 outRgb = rimPremul + fillPremul * (1.0 - rimAlpha);
            float outA = rimAlpha + fillA * (1.0 - rimAlpha);
            return half4(outRgb, outA);
        }
    """
}

/**
 * Zero-allocation AGSL liquid-glass surface modifier for ColorOS 16 cards, pills, and sub-tiles.
 * Caches [RuntimeShader] and [ShaderBrush] across frames, updating only scalar uniforms inside
 * `drawBehind`, with graceful fallback to [ColorOsMixColorTokens] in preview/software rendering.
 */
fun Modifier.colorOsAgslGlassSurface(
    cornerRadius: Dp,
    isActive: Boolean = false,
    isDarkTheme: Boolean = true,
    hasBackdropBlur: Boolean = true,
): Modifier =
    composed {
        val shader = remember {
            runCatching { RuntimeShader(ColorOsAgslLiquidGlass.SHADER_SOURCE) }.getOrNull()
        }
        val shaderBrush = remember(shader) { shader?.let { ShaderBrush(it) } }
        val fallbackStrokeWidthPx = with(LocalDensity.current) { 1.dp.toPx() }
        val fallbackStroke = remember(fallbackStrokeWidthPx) { Stroke(width = fallbackStrokeWidthPx) }

        val fillColor =
            when {
                isActive -> ColorOsMixColorTokens.ActiveLuminosityLight
                isDarkTheme ->
                    if (hasBackdropBlur) ColorOsMixColorTokens.InactiveLuminosityDark
                    else ColorOsAgslLiquidGlass.FallbackInactiveDark
                else ->
                    if (hasBackdropBlur) ColorOsMixColorTokens.InactiveColorDodgeLight
                    else ColorOsAgslLiquidGlass.FallbackInactiveLight
            }
        val rimColor =
            when {
                isActive -> ColorOsAgslLiquidGlass.RimColorActive
                isDarkTheme -> ColorOsAgslLiquidGlass.RimColorInactiveDark
                else -> ColorOsAgslLiquidGlass.RimColorInactiveLight
            }
        val alphaNear =
            when {
                isActive -> ColorOsAgslLiquidGlass.ALPHA_NEAR_ACTIVE
                isDarkTheme -> ColorOsAgslLiquidGlass.ALPHA_NEAR_INACTIVE_DARK
                else -> ColorOsAgslLiquidGlass.ALPHA_NEAR_INACTIVE_LIGHT
            }
        val alphaFar =
            when {
                isActive -> ColorOsAgslLiquidGlass.ALPHA_FAR_ACTIVE
                isDarkTheme -> ColorOsAgslLiquidGlass.ALPHA_FAR_INACTIVE_DARK
                else -> ColorOsAgslLiquidGlass.ALPHA_FAR_INACTIVE_LIGHT
            }
        val sheenStrength =
            when {
                isActive -> 0.06f
                isDarkTheme -> 0.10f
                else -> 0.16f
            }

        this.drawBehind {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@drawBehind
            val radiusPx = cornerRadius.toPx().coerceAtMost(minOf(w, h) * 0.5f)
            if (shader != null && shaderBrush != null) {
                if (hasBackdropBlur && !isActive) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.04f),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                        blendMode = BlendMode.SrcOver,
                    )
                }
                val strokePx = 1.05.dp.toPx().coerceAtLeast(1f)
                shader.setFloatUniform("uSize", w, h)
                shader.setFloatUniform("uRadius", radiusPx)
                shader.setFloatUniform("uStrokeWidth", strokePx)
                shader.setFloatUniform(
                    "uFillColor",
                    fillColor.red,
                    fillColor.green,
                    fillColor.blue,
                    fillColor.alpha,
                )
                shader.setFloatUniform(
                    "uRimColor",
                    rimColor.red,
                    rimColor.green,
                    rimColor.blue,
                    rimColor.alpha,
                )
                shader.setFloatUniform("uAlphaNear", alphaNear)
                shader.setFloatUniform("uAlphaFar", alphaFar)
                shader.setFloatUniform("uSheenStrength", sheenStrength)
                drawRect(brush = shaderBrush)
            } else {
                drawRoundRect(
                    color =
                        if (isActive) ColorOsMixColorTokens.ActiveLuminosityLight
                        else ColorOsMixColorTokens.InactiveLuminosityDark,
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                )
                if (hasBackdropBlur && !isActive) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.04f),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                        blendMode = BlendMode.SrcOver,
                    )
                }
                drawRoundRect(
                    brush = ColorOsMixColorTokens.specularRimBrush(isActive),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = fallbackStroke,
                )
            }
        }
    }
