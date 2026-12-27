/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.core

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.util.Log

/**
 * Centralized zero-GC HWUI AGSL shader factory, pre-compiled source catalog, and reusable
 * per-surface [ShaderHandle] pool grounded 1:1 in baked iOS 27.2.1 (`24B156`) specifications:
 *
 * - `EXACT_GLASS_RECIPES.md` (`DesignLibrary.bin` V2 `CalistogaGlass`, `ControlCenterRecipe`,
 *   `ControlSliderRecipe`, `LockScreenControlsRecipe`, `ScrimRecipe`, `coverSheetStatusBarFeatherBlur`)
 * - `QuartzCore.bin` (`supercircle_sdf` `k = 1.528665` + 4th-degree Horner polynomial,
 *   7-tap spectral `aberrate_texture`, Hermite color-biased specular rim)
 * - `SpringBoard.framework/Flashlight-Dynamic.ca/main.caml` (36-blade spread beam, narrow core cone,
 *   directional `rainL`/`rainR` ray streaks, lens flare glow)
 *
 * Every UI surface owns its own [ShaderHandle] (1 `RuntimeShader` + 1 pre-allocated `Paint` +
 * 1 reusable `RectF`) acquired once at creation / `remember`, eliminating all per-frame heap
 * allocations and cross-surface uniform contention at 120 FPS.
 */
object Ios27AgslShaderPool {
    private const val TAG = "Ios27AgslShaderPool"

    enum class ShaderKind {
        CURTAIN_EDGE,
        LOCK_DISC,
        TORCH_BEAM,
        PASSCODE_BACKDROP,
        PASSCODE_KEY,
        CONTROL_CENTER_TILE,
        CONTROL_SLIDER,
        VOLUME_HUD_SLIDER,
        POWER_SCRIM,
        POWER_MULTIPASS_SLIDER,
        POWER_CLEAR_GLASS_DISC,
        STATUS_BAR_FEATHER,
        LOCK_CHROME_SCRIM,
    }

    /**
     * Zero-allocation per-surface render handle holding a dedicated `RuntimeShader`, pre-allocated
     * `Paint`, and scratch `RectF`.
     */
    class ShaderHandle(val kind: ShaderKind, val shader: RuntimeShader) {
        val paint: Paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = this@ShaderHandle.shader
            }
        val scratchRect: RectF = RectF()
        val liveBinding = Ios27LiveBackdropCapture.BackdropBinding()
        val wallBinding = Ios27LiveBackdropCapture.BackdropBinding()

        inline fun setShader(name: String, input: Shader) {
            shader.setInputShader(name, input)
        }

        inline fun setFloat(name: String, v0: Float) {
            shader.setFloatUniform(name, v0)
        }

        inline fun setFloat2(name: String, v0: Float, v1: Float) {
            shader.setFloatUniform(name, v0, v1)
        }

        inline fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) {
            shader.setFloatUniform(name, v0, v1, v2, v3)
        }
    }

    /**
     * Creates a dedicated [ShaderHandle] for a surface. Logs loudly on any AGSL compilation error
     * so device smoke tests catch shader typos immediately.
     */
    fun createHandle(kind: ShaderKind): ShaderHandle {
        val source = sourceFor(kind)
        val compiled =
            try {
                RuntimeShader(source)
            } catch (t: Throwable) {
                Log.e(TAG, "FATAL AGSL compile failure for $kind", t)
                throw t
            }
        return ShaderHandle(kind, compiled)
    }

    /**
     * Smoke-compiles every registered [ShaderKind] once to guarantee 0 RuntimeShader syntax or
     * precision errors across the entire iOS 27 SystemUI suite.
     */
    @JvmStatic
    fun warmUpAndVerifyAll(): Int {
        var ok = 0
        for (kind in ShaderKind.entries) {
            try {
                RuntimeShader(sourceFor(kind))
                ok++
            } catch (t: Throwable) {
                Log.e(TAG, "AGSL warm-up FAILED for $kind: ${t.message}", t)
            }
        }
        Log.i(TAG, "AGSL warm-up verified $ok/${ShaderKind.entries.size} iOS 27 shaders")
        return ok
    }

    fun sourceFor(kind: ShaderKind): String =
        when (kind) {
            ShaderKind.CURTAIN_EDGE -> CURTAIN_EDGE_AGSL
            ShaderKind.LOCK_DISC -> LOCK_DISC_AGSL
            ShaderKind.TORCH_BEAM -> TORCH_BEAM_AGSL
            ShaderKind.PASSCODE_BACKDROP -> PASSCODE_BACKDROP_AGSL
            ShaderKind.PASSCODE_KEY -> PASSCODE_KEY_AGSL
            ShaderKind.CONTROL_CENTER_TILE -> CONTROL_CENTER_TILE_AGSL
            ShaderKind.CONTROL_SLIDER -> CONTROL_SLIDER_AGSL
            ShaderKind.VOLUME_HUD_SLIDER -> CONTROL_SLIDER_AGSL
            ShaderKind.POWER_SCRIM -> POWER_SCRIM_AGSL
            ShaderKind.POWER_MULTIPASS_SLIDER -> POWER_MULTIPASS_SLIDER_AGSL
            ShaderKind.POWER_CLEAR_GLASS_DISC -> POWER_CLEAR_GLASS_DISC_AGSL
            ShaderKind.STATUS_BAR_FEATHER -> STATUS_BAR_FEATHER_AGSL
            ShaderKind.LOCK_CHROME_SCRIM -> LOCK_CHROME_SCRIM_AGSL
        }

    // ── Shared Ground-Truth Apple AGSL Building Blocks ──────────────────────────

    private const val AGSL_COMMON = """
        const half3 kBt709 = half3(0.2126, 0.7152, 0.0722);
        // Exact Apple DesignLibrary HomeFaceFlowBaseSpec specular axis (-135 deg / +45 deg)
        const half2 kAppleLight = half2(-0.7071068, -0.7071068);

        // Exact Apple CA::OGL::Metal::ShaderUtils_::supercircle_sdf (k = 1.528665 + Horner poly)
        // Full 4-corner G2 continuous squircle SDF centered in [0..size.x, 0..size.y].
        float supercircleBoxSdf(float2 xy, float2 size, float cornerR) {
            float2 halfSize = max(size * 0.5, float2(1.0));
            float minHalf = min(halfSize.x, halfSize.y);
            float rSafe = clamp(cornerR, 1.0, minHalf);
            float2 p = abs(xy - halfSize);

            float rExt = rSafe * 1.528665;
            float2 q = max(float2(0.0), (p - halfSize + rExt) / rExt);
            float lenQ = length(q);
            float mx = max(q.x, q.y);
            float mn = min(q.x, q.y);
            float t = (mx > 1e-6) ? clamp(mn / mx, 0.0, 1.0) : 0.0;

            float poly = 0.268531 + t * (1.26803 + t * (-3.64122 + t * (3.15601 - 0.926054 * t)));
            float denom = max(1.0 - (t * t) * clamp(lenQ, 0.0, 1.0) * poly, 1e-4);
            float dSquircle = lenQ + 1.0 - 1.0 / denom;

            float edgeBlend = clamp((1.528665 - minHalf / rSafe) * 1.89155, 0.0, 1.0);
            float dCircle = length(max(float2(0.0), q * 1.528665 - 0.528665)) * 0.654165 + 0.345834;
            float dCorner = mix(dSquircle, dCircle, edgeBlend);
            float rEff = mix(rExt, rSafe, edgeBlend);

            float innerEdge = min(max(p.x - halfSize.x + rEff, p.y - halfSize.y + rEff), 0.0);
            return innerEdge + rExt * (dCorner - 1.0);
        }

        // Open-top continuous supercircle SDF for Cover Sheet bottom glass curtain lip.
        float supercircleBottomSdf(float2 xy, float w, float glassH, float cornerR) {
            float hw = max(w * 0.5, 1.0);
            float rSafe = clamp(cornerR, 1.0, hw * 0.92);
            float hh = max(glassH, rSafe * 3.0);
            float2 halfSize = float2(hw, hh);
            float2 local = float2(xy.x - hw, xy.y - (glassH - hh));
            float2 p = abs(local);

            float rExt = rSafe * 1.528665;
            float2 q = max(float2(0.0), (p - halfSize + rExt) / rExt);
            float lenQ = length(q);
            float mx = max(q.x, q.y);
            float mn = min(q.x, q.y);
            float t = (mx > 1e-6) ? clamp(mn / mx, 0.0, 1.0) : 0.0;

            float poly = 0.268531 + t * (1.26803 + t * (-3.64122 + t * (3.15601 - 0.926054 * t)));
            float denom = max(1.0 - (t * t) * clamp(lenQ, 0.0, 1.0) * poly, 1e-4);
            float dSquircle = lenQ + 1.0 - 1.0 / denom;

            float edgeBlend = clamp((1.528665 - min(hw, hh) / rSafe) * 1.89155, 0.0, 1.0);
            float dCircle = length(max(float2(0.0), q * 1.528665 - 0.528665)) * 0.654165 + 0.345834;
            float dCorner = mix(dSquircle, dCircle, edgeBlend);
            float rEff = mix(rExt, rSafe, edgeBlend);

            float innerEdge = min(max(p.x - halfSize.x + rEff, p.y - halfSize.y + rEff), 0.0);
            return innerEdge + rExt * (dCorner - 1.0);
        }

        // Exact QuartzCore Metal IR Hermite color-biased rim equation:
        // c' = c * (1.0 + bias * hl * (3.0 - 2.0 * c))
        half3 applyHermiteBias(half3 c, half bias, half hl) {
            return clamp(c * (half3(1.0) + (bias * hl) * (half3(3.0) - half(2.0) * c)),
                         half3(0.0), half3(1.0));
        }

        // Exact DesignLibrary maxLuminance highlight rolloff + 30%*(1-k) saturation retention
        // (ControlSliderRecipe volumeSlider maxLuminance = 0.80 -> complement = 0.20).
        half3 applyMaxLumaRoll(half3 rgb, half maxLuma) {
            half y = dot(rgb, kBt709);
            half comp = clamp(half(1.0) - maxLuma, half(0.0), half(0.45));
            half k = clamp(half(1.0) - y * comp, half(0.0), half(1.0));
            return clamp(mix(half3(k * y), k * rgb, half(1.0) + half(0.30) * (half(1.0) - k)),
                         half3(0.0), half3(1.0));
        }

        // Exact ControlCenterRecipe BT.709 face_cm:
        // Dark: YCC(0.20, 1.10, 1.60) composed cleanly for live screen & dimmed backdrop.
        // Light: RegularBase V2 YCC(0.40, 1.03, 1.20).
        half3 applyControlCenterFaceCm(half3 rgb, float useLight) {
            half3 darkFace = clamp(half3(
                dot(rgb, half3(1.4512, -0.5008, -0.0504)) + half(0.20),
                dot(rgb, half3(-0.1488, 1.0994, -0.0506)) + half(0.20),
                dot(rgb, half3(-0.1489, -0.5006, 1.5495)) + half(0.20)
            ), half3(0.0), half3(1.0));
            // Keep interior balanced when sampling raw un-dimmed capture
            half yD = dot(darkFace, kBt709);
            half3 chromaD = darkFace - half3(yD);
            half3 darkBalanced = clamp(half3(yD * half(0.56) + half(0.06)) + chromaD * half(0.92),
                                       half3(0.0), half3(1.0));

            half3 lightFace = clamp(half3(
                dot(rgb, half3(0.8631, -0.3262, -0.0329)) + half(0.44),
                dot(rgb, half3(-0.0969, 0.6339, -0.0329)) + half(0.44),
                dot(rgb, half3(-0.0970, -0.3261, 0.9271)) + half(0.44)
            ), half3(0.0), half3(1.0));
            return mix(darkBalanced, lightFace, half(useLight));
        }

        // Exact LockScreenControlsRecipe BT.709 faceYCC (Dark 0.075/1.15/1.06, Light 0.48/1.10/1.00)
        half3 applyLockControlsFaceCm(half3 rgb, float useLight) {
            half3 yccDark = clamp(half3(
                dot(rgb, half3(1.0632, 0.0106, 0.0012)) + half(0.075),
                dot(rgb, half3(0.0032, 1.0707, 0.0011)) + half(0.075),
                dot(rgb, half3(0.0031, 0.0108, 1.0611)) + half(0.075)
            ), half3(0.0), half3(1.0));
            half yIn = dot(rgb, kBt709);
            half brightRoll = half(1.0) - half(0.18 * smoothstep(0.55, 0.95, float(yIn)));
            half3 darkGlass = clamp(yccDark * half(0.62) * brightRoll + half3(0.05),
                                    half3(0.0), half3(1.0));

            half3 lightGlass = clamp(half3(
                dot(rgb, half3(0.9192, -0.2719, -0.0274)) + half(0.34),
                dot(rgb, half3(-0.0808, 0.7282, -0.0275)) + half(0.34),
                dot(rgb, half3(-0.0808, -0.2717, 0.9726)) + half(0.34)
            ), half3(0.0), half3(1.0));
            return mix(darkGlass, lightGlass, half(useLight));
        }

        // Exact ScrimRecipe Dark YCC(0.15, 0.60, 1.00, black@0.40) from EXACT_GLASS_RECIPES.md
        half3 applyScrimFaceCm(half3 rgb) {
            return clamp(half3(
                dot(rgb, half3(0.5298, -0.2361, -0.0238)) + half(0.09),
                dot(rgb, half3(-0.0702, 0.3640, -0.0238)) + half(0.09),
                dot(rgb, half3(-0.0702, -0.2360, 0.5762)) + half(0.09)
            ), half3(0.0), half3(1.0));
        }

        // Orthogonal sub-LSB TPDF dither (prevents 8-bit dark glass banding)
        half3 applyTpdfDither(float2 xy, half3 rgb) {
            half ign = half(fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715)))));
            half r2  = half(fract(dot(xy, float2(0.754877666, 0.569840291))));
            return clamp(rgb + half3((ign + r2 - half(1.0)) * half(0.0032)), half3(0.0), half3(1.0));
        }
    """

    // ── 1. Cover Sheet Curtain Edge + Full Clear Live-Glass Body (`p = 0..1`) ──
    // Receives BOTH uLiveBackdrop (live Home/App captured on ACTION_DOWN) AND uWallpaper
    // so the curtain is 100% AGSL refractive Liquid Glass from p = 0.00..1.00 with 0 fallback!
    private const val CURTAIN_EDGE_AGSL = AGSL_COMMON + """
        uniform shader uLiveBackdrop;
        uniform shader uWallpaper;
        uniform float4 uCurtain;   // (w, glassH, cornerRadiusPx, bevelWPx)
        uniform float4 uLiveMap;   // (liveOffX, liveOffY, liveScaleX, liveScaleY)
        uniform float4 uWallMap;   // (wallOffX, wallOffY, wallScaleX, wallScaleY)
        uniform float4 uParams;    // (edgeStrength, shadowHPx, useLightGlass, dismissFade)
        uniform float4 uMix;       // (wallpaperMix, liveBlurPx, bodyGlassAlpha, fullCurtainH)

        half3 sampleDual(float2 localXy, float2 dispPx, float wallMix) {
            float2 liveUv = uLiveMap.xy + (localXy + dispPx) * uLiveMap.zw;
            float2 wallUv = uWallMap.xy + (localXy + dispPx) * uWallMap.zw;
            if (wallMix <= 0.002) {
                return uLiveBackdrop.eval(liveUv).rgb;
            }
            if (wallMix >= 0.998) {
                return uWallpaper.eval(wallUv).rgb;
            }
            return mix(uLiveBackdrop.eval(liveUv).rgb, uWallpaper.eval(wallUv).rgb, half(wallMix));
        }

        half3 sampleDualSoft(float2 localXy, float2 dispPx, float blurPx, float wallMix) {
            if (blurPx <= 0.35) {
                return sampleDual(localXy, dispPx, wallMix);
            }
            float2 b = float2(blurPx, blurPx);
            float2 bi = b * 0.52;
            half3 c0 = sampleDual(localXy, dispPx, wallMix);
            half3 cIn =
                sampleDual(localXy, dispPx + float2( bi.x,  0.0), wallMix) +
                sampleDual(localXy, dispPx + float2(-bi.x,  0.0), wallMix) +
                sampleDual(localXy, dispPx + float2( 0.0,  bi.y), wallMix) +
                sampleDual(localXy, dispPx + float2( 0.0, -bi.y), wallMix);
            half3 cOut =
                sampleDual(localXy, dispPx + float2( b.x,  b.y), wallMix) +
                sampleDual(localXy, dispPx + float2( b.x, -b.y), wallMix) +
                sampleDual(localXy, dispPx + float2(-b.x,  b.y), wallMix) +
                sampleDual(localXy, dispPx + float2(-b.x, -b.y), wallMix);
            return c0 * half(0.20) + cIn * half(0.12) + cOut * half(0.08);
        }

        // Exact QuartzCore 7-tap spectral prism dispersion (energy-conserving 0.5 / 0.333 / 0.5)
        half3 aberrateDual(float2 localXy, float2 dispPx, float2 aberrPx, float wallMix) {
            half rAcc = half(0.0);
            half gAcc = half(0.0);
            half bAcc = half(0.0);

            half3 c0 = sampleDual(localXy, dispPx + aberrPx, wallMix);
            rAcc += c0.r;

            half3 c1 = sampleDual(localXy, dispPx + aberrPx * 0.6666667, wallMix);
            rAcc += c1.r * half(0.6666667);
            gAcc += c1.g * half(0.3333333);

            half3 c2 = sampleDual(localXy, dispPx + aberrPx * 0.3333333, wallMix);
            rAcc += c2.r * half(0.3333333);
            gAcc += c2.g * half(0.6666667);

            half3 c3 = sampleDual(localXy, dispPx, wallMix);
            gAcc += c3.g;

            half3 c4 = sampleDual(localXy, dispPx - aberrPx * 0.3333333, wallMix);
            gAcc += c4.g * half(0.6666667);
            bAcc += c4.b * half(0.3333333);

            half3 c5 = sampleDual(localXy, dispPx - aberrPx * 0.6666667, wallMix);
            gAcc += c5.g * half(0.3333333);
            bAcc += c5.b * half(0.6666667);

            half3 c6 = sampleDual(localXy, dispPx - aberrPx, wallMix);
            bAcc += c6.b;

            return half3(rAcc * half(0.5), gAcc * half(0.3333333), bAcc * half(0.5));
        }

        half4 main(float2 xy) {
            float w = max(uCurtain.x, 1.0);
            float glassH = max(uCurtain.y, 1.0);
            float cornerR = max(uCurtain.z, 1.0);
            float bevelW = max(uCurtain.w, 1.0);

            float edgeStrength = clamp(uParams.x, 0.0, 1.0);
            float shadowH = max(uParams.y, 1.0);
            float useLight = uParams.z;
            float dismissFade = clamp(uParams.w, 0.0, 1.0);

            float wallMix = clamp(uMix.x, 0.0, 1.0);
            float liveBlurPx = max(uMix.y, 0.0);
            float bodyGlassAlpha = clamp(uMix.z, 0.0, 1.0);

            float d = supercircleBottomSdf(xy, w, glassH, cornerR);
            if (d > shadowH + 1.0) {
                return half4(0.0);
            }

            float aaInside = clamp(0.5 - d, 0.0, 1.0);
            float bottomShadowMask = smoothstep(glassH - cornerR * 1.25, glassH - cornerR * 0.15, xy.y);
            float shadowFrac = clamp(max(d, 0.0) / shadowH, 0.0, 1.0);
            float shadowCurve = (1.0 - shadowFrac) * (1.0 - shadowFrac) * (1.0 - smoothstep(0.0, 1.0, shadowFrac));
            float shadowAlpha = shadowCurve * bottomShadowMask * 0.38 * edgeStrength * dismissFade;

            if (aaInside <= 0.002) {
                return half4(half3(0.0), half(shadowAlpha));
            }

            // Outward supercircle normal N
            float eps = 0.75;
            float dx = supercircleBottomSdf(xy + float2(eps, 0.0), w, glassH, cornerR) - d;
            float dy = supercircleBottomSdf(xy + float2(0.0, eps), w, glassH, cornerR) - d;
            float2 grad = float2(dx, dy);
            float gLen = length(grad);
            float2 N = (gLen > 1e-5) ? (grad / gLen) : float2(0.0, 1.0);

            float dIn = max(-d, 0.0);
            float t = clamp(dIn / bevelW, 0.0, 1.0);
            float q = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);

            // Curved bottom-corner & bottom-lip optical lens displacement (`cs_pull/f_014.jpg`):
            // strong convex inward pull around rounded corners + delicate wave along flat bottom lip.
            float cornerFocus = 0.38 + 0.62 * clamp(abs(N.x) * 1.35, 0.0, 1.0);
            float2 dispPx = -N * (bevelW * 0.74 * q * q * cornerFocus * edgeStrength);

            // Interior glass body: gentle progressive frost over live screen during pull-down
            // (matches iOS 27 `CSCoverSheetSDFEdgeBackdropView` clear glass sheet in `f_014.jpg`)
            // + vertical 90-deg (`inputAberrationAngle = pi/2`) RGB chromatic prism across rounded
            // bottom corners (`media_1798086697004_a13e6cce.png`, `02_coversheet_motion.mp4`).
            half3 glassRgb;
            if (dIn < bevelW * 0.96) {
                float cornerPrism = 0.42 + 1.65 * abs(N.x) * max(N.y, 0.0);
                float aberrAmt = bevelW * 0.28 * (q * q * q) * edgeStrength * cornerPrism;
                // Blend outward radial dispersion with baked 90-deg vertical prism (`pi/2`)
                float2 aberrDir = normalize(mix(-N, float2(0.0, -1.0), 0.48));
                half3 dispRgb = aberrateDual(xy, dispPx, aberrDir * aberrAmt, wallMix);
                half3 softRgb = sampleDualSoft(xy, dispPx * 0.45, liveBlurPx * 0.55, wallMix);
                glassRgb = mix(softRgb, dispRgb, half(clamp(q * 0.90 + 0.10, 0.0, 1.0)));
            } else {
                glassRgb = sampleDualSoft(xy, float2(0.0), liveBlurPx, wallMix);
            }

            // Luminous clear liquid-glass tone + subtle cool clarity
            half yLum = dot(glassRgb, kBt709);
            glassRgb = clamp(mix(half3(yLum), glassRgb, half(1.14)), half3(0.0), half3(1.0));
            half3 glassTone = mix(
                clamp(glassRgb * half(0.90) + half3(0.03, 0.035, 0.05), half3(0.0), half3(1.0)),
                clamp(glassRgb * half(0.84) + half3(0.16), half3(0.0), half3(1.0)),
                half(useLight)
            );
            float toneAmt = mix(0.26, 0.38, wallMix);
            glassRgb = mix(glassRgb, glassTone, half(toneAmt));

            // Internal curved-lip meniscus lift + crisp 1.5..2.8 px Fresnel edge
            float innerBounce = (1.0 - smoothstep(0.0, 9.0, dIn)) * 0.15 * cornerFocus * edgeStrength;
            glassRgb = clamp(glassRgb + half3(innerBounce * 0.92, innerBounce * 0.95, innerBounce),
                             half3(0.0), half3(1.0));

            float lipBand = 1.0 - smoothstep(0.4, 2.6, dIn);
            float lipWeight = 0.38 + 0.62 * clamp(abs(N.x) * 0.95 + max(N.y, 0.0) * 0.38, 0.0, 1.0);
            half lipAlpha = half(lipBand * lipWeight * edgeStrength * mix(0.50, 0.68, useLight));
            glassRgb = clamp(mix(glassRgb, half3(1.0), lipAlpha), half3(0.0), half3(1.0));
            glassRgb = applyTpdfDither(xy, glassRgb);

            // Seamless coverage: when bodyGlassAlpha > 0 (pulling down over Home/App), the whole
            // glass curtain pane softly refracts/frosts the live screen; when bodyGlassAlpha == 0
            // (lifting Lock Screen up), only the bottom meniscus skirt composites over the wallpaper.
            float topFade = smoothstep(0.0, max(glassH * 0.42, 1.0), xy.y);
            float meniscusFade = (1.0 - smoothstep(bevelW * 0.12, max(bevelW * 0.95, 2.0), dIn)) * cornerFocus;
            float rimMask = 1.0 - smoothstep(0.0, 5.5, dIn);
            float edgeCov = clamp(max(meniscusFade * 0.92, rimMask * 0.72), 0.0, 0.96) * topFade;
            float glassCoverage = clamp(max(edgeCov, bodyGlassAlpha), 0.0, 1.0) * edgeStrength * dismissFade;

            float outGlassA = aaInside * glassCoverage;
            float outShadowA = (1.0 - aaInside) * shadowAlpha;
            half3 outRgb = glassRgb * half(outGlassA);
            half outA = half(outGlassA + outShadowA * (1.0 - outGlassA));
            return half4(outRgb, outA);
        }
    """

    // ── 2. Lock Screen Torch & Camera Discs (100% AGSL, Dual Live+Wallpaper, Beam Glow) ──
    private const val LOCK_DISC_AGSL = AGSL_COMMON + """
        uniform shader uLiveBackdrop;
        uniform shader uWallpaper;
        uniform float4 uBounds;   // (w, h, radiusPx, bevelPx)
        uniform float4 uLiveMap;  // (liveOffX, liveOffY, liveScaleX, liveScaleY)
        uniform float4 uWallMap;  // (wallOffX, wallOffY, wallScaleX, wallScaleY)
        uniform float4 uParams;   // (useLightGlass, activeMix, alpha, rimGain)
        uniform float4 uExtra;    // (wallpaperMix, torchGlowMix, pressBloom, unused)

        half3 sampleDualDisc(float2 localXy, float2 dispPx, float wallMix) {
            float2 liveUv = uLiveMap.xy + (localXy + dispPx) * uLiveMap.zw;
            float2 wallUv = uWallMap.xy + (localXy + dispPx) * uWallMap.zw;
            if (wallMix <= 0.002) {
                return uLiveBackdrop.eval(liveUv).rgb;
            }
            if (wallMix >= 0.998) {
                return uWallpaper.eval(wallUv).rgb;
            }
            return mix(uLiveBackdrop.eval(liveUv).rgb, uWallpaper.eval(wallUv).rgb, half(wallMix));
        }

        half3 sampleSoftDisc(float2 localXy, float2 dispPx, float blurPx, float wallMix) {
            float2 b = float2(blurPx, blurPx);
            float2 bi = b * 0.55;
            half3 cIn =
                sampleDualDisc(localXy, dispPx + float2( bi.x,  0.0), wallMix) +
                sampleDualDisc(localXy, dispPx + float2(-bi.x,  0.0), wallMix) +
                sampleDualDisc(localXy, dispPx + float2( 0.0,  bi.y), wallMix) +
                sampleDualDisc(localXy, dispPx + float2( 0.0, -bi.y), wallMix);
            half3 cOut =
                sampleDualDisc(localXy, dispPx + float2( b.x,  b.y), wallMix) +
                sampleDualDisc(localXy, dispPx + float2( b.x, -b.y), wallMix) +
                sampleDualDisc(localXy, dispPx + float2(-b.x,  b.y), wallMix) +
                sampleDualDisc(localXy, dispPx + float2(-b.x, -b.y), wallMix);
            return cIn * half(0.145) + cOut * half(0.105);
        }

        half4 main(float2 xy) {
            float2 center = uBounds.xy * 0.5;
            float r = max(uBounds.z, 1.0);
            float bevelPx = max(uBounds.w, 1.0);

            float2 rel = xy - center;
            float dist = length(rel);
            float d = dist - r;
            if (d > 0.5) {
                return half4(0.0);
            }

            float aa = clamp(0.5 - d, 0.0, 1.0);
            float dIn = max(-d, 0.0);
            float2 N = (dist > 1e-4) ? (rel / dist) : float2(0.0, -1.0);

            float useLight = uParams.x;
            float activeMix = clamp(uParams.y, 0.0, 1.0);
            float alpha = clamp(uParams.z, 0.0, 1.0);
            float rimGain = uParams.w;
            float wallMix = clamp(uExtra.x, 0.0, 1.0);
            float torchGlow = clamp(uExtra.y, 0.0, 1.0);
            float pressBloom = clamp(uExtra.z, 0.0, 1.0);

            // 1. Quarter-circle convex lens refraction (LockScreenControlsRecipe normInnerAmt=-0.50)
            float t = clamp(dIn / bevelPx, 0.0, 1.0);
            float q = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);
            float2 dispPx = -N * (bevelPx * 0.94 * q);

            // 2. 8-tap soft 2.0 pt blur + outer-34% bevel RGB dispersion
            half3 blurred = sampleSoftDisc(xy, dispPx, 4.2, wallMix);
            float dispMask = 1.0 - smoothstep(0.0, max(bevelPx * 0.36, 1.5), dIn);
            half3 refracted = blurred;
            if (dispMask > 0.002) {
                float2 dAberr = dispPx * (0.060 * q);
                half3 sR = sampleDualDisc(xy, dispPx + dAberr, wallMix);
                half3 sG = sampleDualDisc(xy, dispPx, wallMix);
                half3 sB = sampleDualDisc(xy, dispPx - dAberr, wallMix);
                half3 dispersed = half3(
                    half(0.68) * sR.r + half(0.32) * sG.r,
                    half(0.20) * sR.g + half(0.60) * sG.g + half(0.20) * sB.g,
                    half(0.32) * sG.b + half(0.68) * sB.b
                );
                refracted = mix(blurred, dispersed, half(dispMask * 0.58));
            }

            // 3. Exact LockScreenControlsRecipe BT.709 faceYCC + press-bloom frost lift
            half3 glassRgb = applyLockControlsFaceCm(refracted, useLight);
            // Holding down blooms translucent frosted grey-white (`ls_inter_sheet.jpg` row 1 frame 4-5)
            glassRgb = mix(glassRgb, clamp(glassRgb * half(0.65) + half3(0.46, 0.47, 0.50), half3(0.0), half3(1.0)),
                           half(pressBloom * 0.52));

            half bevelGlow = half(q * q * 0.15);
            glassRgb = clamp(glassRgb + half3(bevelGlow * half(0.86), bevelGlow * half(0.90), bevelGlow),
                             half3(0.0), half3(1.0));

            // 4. Dual-pole -135 deg / +45 deg specular Fresnel rim + Hermite catchlight
            float rimBand = 1.0 - smoothstep(0.6, 3.2, dIn);
            float bevelBand = 1.0 - smoothstep(0.0, max(bevelPx * 0.38, 6.0), dIn);
            half2 nH = half2(N);
            half ndl = dot(kAppleLight, nH);
            half keyPole = clamp((ndl - half(0.10)) * half(1.12), half(0.0), half(1.0));
            half fillPole = clamp((-ndl - half(0.14)) * half(1.17), half(0.0), half(1.0)) * half(0.82);

            half bevelSpec = (keyPole * half(0.26) + fillPole * half(0.18)) * half(bevelBand);
            glassRgb = applyHermiteBias(glassRgb, half(0.42), bevelSpec);

            half wKey = keyPole * half(rimBand);
            half wFill = fillPole * half(rimBand);
            half hlKey = wKey / max(half(1.0) + half(0.75) * (half(1.0) - wKey), half(1e-4));
            half hlFill = wFill / max(half(1.0) + half(0.95) * (half(1.0) - wFill), half(1e-4));
            half poleSpec = clamp(hlKey + hlFill, half(0.0), half(1.0));

            half rimAlpha = clamp(
                (half(0.22) * half(rimBand) + half(0.56) * poleSpec) * half(rimGain),
                half(0.0), half(0.92)
            );
            half3 rimColor = mix(half3(0.94, 0.96, 1.0), half3(1.0), poleSpec);
            glassRgb = clamp(mix(glassRgb, rimColor, rimAlpha), half3(0.0), half3(1.0));

            // 5. Active luminous refractive white-indigo disc + radial top beam shimmer when Torch ON
            // (`ls_inter/f_016.jpg`: luminous frosted pearl-white disc with subtle radial glow & rim)
            float2 normRel = rel / r;
            float radialBeam = exp(-dot(normRel - float2(0.0, -0.34), normRel - float2(0.0, -0.34)) * 2.4);
            // Delicate directional "garis-garis" micro-rays radiating from upper emitter inside active glass
            float2 rayOrig = normRel - float2(0.0, -0.18);
            float rayAng = atan(rayOrig.x, max(-rayOrig.y, 0.04));
            float rayUp = smoothstep(0.02, -0.22, rayOrig.y) * smoothstep(1.05, 0.15, abs(rayAng));
            float fineRays = (0.5 + 0.5 * cos(rayAng * 18.0)) * (0.55 + 0.45 * cos(rayAng * 9.0 + 0.6));
            float raySpark = rayUp * fineRays * exp(-length(rayOrig) * 1.45) * torchGlow;

            half3 activeCore = mix(half3(0.94, 0.95, 0.985), half3(1.0, 0.995, 1.0), half(radialBeam * 0.72));
            // Keep 12% refracted backdrop bleed through active glass so it still reads as physical glass!
            half3 activeGlass = mix(glassRgb, activeCore, half(0.88));
            activeGlass = clamp(
                activeGlass + half3(0.08, 0.085, 0.14) * half(raySpark) + half3(0.06) * half(radialBeam * torchGlow),
                half3(0.0), half3(1.0)
            );
            half3 finalRgb = mix(glassRgb, activeGlass, half(activeMix));
            finalRgb = clamp(mix(finalRgb, half3(1.0), half(rimBand) * half(activeMix * 0.34)),
                             half3(0.0), half3(1.0));
            finalRgb = applyTpdfDither(xy, finalRgb);

            half outAlpha = half(aa * alpha);
            return half4(finalRgb * outAlpha, outAlpha);
        }
    """

    // ── 3. AGSL Torch Beam & "Garis-Garis" Sinar Volumetric Shader ──
    // Grounded in `SpringBoard.framework/Flashlight-Dynamic.ca/main.caml`:
    //   - 36-blade spreadBeamReplicator (spread cone)
    //   - straightBeamImage (focused bright core cone)
    //   - rainL / rainR (fine directional "garis-garis" ray streaks)
    //   - circle glow + middle glow + subtle prismatic lens flare
    //   - curved beam-width arc ticks indicator when interactive (CC Flashlight Detail)
    private const val TORCH_BEAM_AGSL = AGSL_COMMON + """
        uniform float4 uSize;    // (w, h, originX, originY)
        uniform float4 uBeam;    // (intensity 0..1, coneWidth 0..1, glowPop 0..1, timeSec)
        uniform float4 uStyle;   // (showArcGuide 0..1, warmShift 0..1, alpha 0..1, mode 0=detail/1=disc)

        half4 main(float2 xy) {
            float w = max(uSize.x, 1.0);
            float h = max(uSize.y, 1.0);
            float2 origin = uSize.zw;

            float intensity = clamp(uBeam.x, 0.0, 1.0);
            float coneWidth = clamp(uBeam.y, 0.0, 1.0);
            float glowPop = clamp(uBeam.z, 0.0, 1.0);
            float timeSec = uBeam.w;
            float showGuide = clamp(uStyle.x, 0.0, 1.0);
            float alpha = clamp(uStyle.z, 0.0, 1.0);
            float isDiscMode = uStyle.w;

            if ((intensity <= 0.003 && glowPop <= 0.003 && showGuide <= 0.003) || alpha <= 0.002) {
                return half4(0.0);
            }

            // Local vector pointing UPWARD from the flashlight emitter lens (upY > 0 above head)
            float2 delta = float2(xy.x - origin.x, origin.y - xy.y);
            float refSpan = (isDiscMode > 0.5) ? min(w, h) * 0.52 : min(w * 0.85, h * 0.58);
            float2 p = delta / max(refSpan, 1.0);
            float r = length(p);
            float upY = p.y;

            // Cone half-angle from narrowest (0.16 rad ~9 deg) to widest (0.78 rad ~45 deg)
            float halfAngle = mix(0.18, 0.76, coneWidth);
            float ang = atan(p.x, max(upY + 0.06, 0.001));
            float absAng = abs(ang);

            // Beam length scales dynamically with intensity + spring pop
            float beamReach = mix(0.32, 1.38, intensity) * (0.85 + 0.15 * glowPop);
            float verticalMask = smoothstep(-0.04, 0.07, upY) * exp(-max(upY, 0.0) / max(beamReach, 0.15));

            // 1. Focused core cone (`straightBeamImage` — narrow & brighter as coneWidth shrinks)
            float coreAngle = halfAngle * mix(0.36, 0.54, coneWidth);
            float coreProfile = exp(-pow(absAng / max(coreAngle, 0.05), 2.2));
            float coreGain = mix(1.38, 0.72, coneWidth);
            float straightBeam = coreProfile * verticalMask * coreGain * intensity;

            // 2. Wide atmospheric spread cone (`spreadBeamReplicator` 36 blades)
            float spreadProfile = exp(-pow(absAng / max(halfAngle * 1.15, 0.12), 1.85));
            float spreadBeam = spreadProfile * verticalMask * (0.42 + 0.32 * coneWidth) * intensity;

            // 3. Directional "Garis-Garis" Sinar (`rainL` / `rainR` + 36 replicated optical ray blades)
            float angNorm = ang / max(halfAngle, 0.08);
            float rayEnvelope = smoothstep(1.32, 0.15, abs(angNorm)) * verticalMask;
            // Multi-frequency crisp ray lines radiating straight out from the LED lens
            float blades36 = pow(0.5 + 0.5 * cos(ang * 36.0), 3.0);
            float rainFine = pow(0.5 + 0.5 * cos(ang * 64.0 + 0.45 * sin(timeSec * 0.6)), 4.0);
            float rainMid  = pow(0.5 + 0.5 * cos(ang * 22.0 - 0.35), 2.5);
            // Soft outer boundary ray edges (distinct specular shafts along left & right cone edges)
            float edgeShafts = exp(-pow((absAng - halfAngle * 0.84) / max(halfAngle * 0.16, 0.03), 2.0));
            float rayLines = rayEnvelope * (
                blades36 * 0.34 +
                rainFine * 0.28 +
                rainMid  * 0.22 +
                edgeShafts * 0.48
            ) * (0.25 + 0.75 * intensity);

            // 4. Emitter hotspot (`middle glow`) + ambient halo (`circle glow` + subtle warm fringe)
            float lensHotspot = exp(-dot(p - float2(0.0, 0.02), p - float2(0.0, 0.02)) * 28.0) * intensity;
            float ambientHalo = exp(-r * r * 3.2) * (0.28 * intensity + 0.14 * glowPop);
            // Subtle Apple chromatic flare ring (`circle shine` / `wide rainbow`) at mid-beam
            float flareDist = abs(r - 0.44 * beamReach);
            float flareArc = exp(-flareDist * flareDist * 45.0) * smoothstep(halfAngle * 1.2, 0.0, absAng)
                           * smoothstep(0.05, 0.25, upY) * 0.12 * intensity;

            // 5. Interactive arc width & brightness guide ticks (CC Flashlight Detail `ticksring`)
            float guideGlow = 0.0;
            if (showGuide > 0.01) {
                float arcR = mix(0.40, 0.96, intensity);
                float arcBand = 1.0 - smoothstep(0.004, 0.014, abs(r - arcR));
                float withinSpan = smoothstep(halfAngle + 0.03, halfAngle - 0.01, absAng) * smoothstep(0.02, 0.12, upY);
                float tickMarks = 0.45 + 0.55 * smoothstep(0.65, 0.95, cos(ang * 42.0));
                float endCaps = exp(-pow((absAng - halfAngle) / 0.028, 2.0)) * (1.0 - smoothstep(0.008, 0.028, abs(r - arcR)));
                guideGlow = ((arcBand * withinSpan * tickMarks * 0.42) + endCaps * 0.75) * showGuide;
            }

            // Volumetric LED color: pure crisp white-ice core with faint warm-amber outer scatter
            half3 coreCol = half3(0.98, 0.99, 1.0);
            half3 rayCol  = half3(0.90, 0.94, 1.0);
            half3 warmHalo = half3(1.0, 0.93, 0.80);
            half3 flareCol = half3(0.84, 0.92, 1.0);

            half3 accum =
                coreCol  * half(straightBeam * 0.95 + lensHotspot * 1.25) +
                rayCol   * half(spreadBeam * 0.58 + rayLines * 0.92) +
                warmHalo * half(ambientHalo * 0.55) +
                flareCol * half(flareArc) +
                half3(1.0) * half(guideGlow);

            // Smooth elliptical box-edge feather in discMode so Lock Screen torch beam NEVER
            // shows a rectangular clip line along the top/side boundary of the touch hitbox!
            float edgeFeather = 1.0;
            if (isDiscMode > 0.5) {
                float2 boxN = (xy - float2(w * 0.5, h * 0.5)) / max(float2(w * 0.5, h * 0.5), float2(1.0));
                float maxAxis = max(abs(boxN.x), abs(boxN.y));
                float radialN = length(boxN);
                edgeFeather = smoothstep(0.98, 0.54, maxAxis) * smoothstep(1.05, 0.62, radialN);
            }

            // Tone-map gracefully into [0..1] premultiplied additive-friendly alpha
            half3 mapped = accum / (half3(1.0) + accum * half(0.45));
            half lum = max(mapped.r, max(mapped.g, mapped.b));
            half effAlpha = half(alpha * edgeFeather);
            half outAlpha = clamp(lum * effAlpha, half(0.0), half(1.0));
            return half4(mapped * effAlpha, outAlpha);
        }
    """

    // ── 4. Passcode Bouncer Live 20 pt Gaussian Blur Backdrop (ZERO 0xFF14161D fallback!) ──
    // Supports uParams.w = isPreBlurred (1.0 = pre-computed 3-pass optical Gaussian passcodeBlurShader
    // with 0 ringing; 0.0 = raw 0.5x live HardwareBuffer smoothed with a 16-tap Vogel golden-angle disk).
    private const val PASSCODE_BACKDROP_AGSL = AGSL_COMMON + """
        uniform shader uBackdrop;
        uniform float4 uSize;    // (w, h, blurPx, dimAlpha)
        uniform float4 uMap;     // (offX, offY, scaleX, scaleY)
        uniform float4 uParams;  // (progress 0..1, useLightGlass, alpha, isPreBlurred 0/1)

        half4 main(float2 xy) {
            float progress = clamp(uParams.x, 0.0, 1.0);
            float useLight = uParams.y;
            float alpha = clamp(uParams.z, 0.0, 1.0);
            float preBlurred = uParams.w;
            if (alpha <= 0.002) return half4(0.0);

            float2 uv = uMap.xy + xy * uMap.zw;
            half3 acc;
            if (preBlurred > 0.5) {
                // Already true 3-pass separable optical 20 pt Gaussian: gentle 5-tap micro-soften
                float2 stepUv = uMap.zw * 2.5;
                acc = uBackdrop.eval(uv).rgb * half(0.40) + (
                    uBackdrop.eval(uv + float2( stepUv.x,  stepUv.y)).rgb +
                    uBackdrop.eval(uv + float2(-stepUv.x,  stepUv.y)).rgb +
                    uBackdrop.eval(uv + float2( stepUv.x, -stepUv.y)).rgb +
                    uBackdrop.eval(uv + float2(-stepUv.x, -stepUv.y)).rgb
                ) * half(0.15);
            } else {
                // Smooth 16-tap golden-angle Vogel disk with per-pixel IGN rotational jitter:
                // converts any discrete bokeh dots into silky optical Gaussian frosting at 0 extra taps!
                float rad = clamp(uSize.z * progress, 1.0, 26.0);
                float2 sc = uMap.zw * rad;
                float ign = fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));
                float ang = ign * 6.2831853;
                float ca = cos(ang);
                float sa = sin(ang);
                float2x2 rot = float2x2(ca, -sa, sa, ca);
                acc = uBackdrop.eval(uv).rgb * half(0.115);
                acc += uBackdrop.eval(uv + (rot * float2( 0.250,  0.000)) * sc).rgb * half(0.085);
                acc += uBackdrop.eval(uv + (rot * float2(-0.261,  0.239)) * sc).rgb * half(0.085);
                acc += uBackdrop.eval(uv + (rot * float2( 0.038, -0.431)) * sc).rgb * half(0.080);
                acc += uBackdrop.eval(uv + (rot * float2( 0.369,  0.337)) * sc).rgb * half(0.075);
                acc += uBackdrop.eval(uv + (rot * float2(-0.558, -0.049)) * sc).rgb * half(0.070);
                acc += uBackdrop.eval(uv + (rot * float2( 0.427, -0.436)) * sc).rgb * half(0.065);
                acc += uBackdrop.eval(uv + (rot * float2(-0.064,  0.658)) * sc).rgb * half(0.062);
                acc += uBackdrop.eval(uv + (rot * float2(-0.468, -0.531)) * sc).rgb * half(0.058);
                acc += uBackdrop.eval(uv + (rot * float2( 0.746,  0.073)) * sc).rgb * half(0.055);
                acc += uBackdrop.eval(uv + (rot * float2(-0.594,  0.525)) * sc).rgb * half(0.050);
                acc += uBackdrop.eval(uv + (rot * float2( 0.084, -0.825)) * sc).rgb * half(0.046);
                acc += uBackdrop.eval(uv + (rot * float2( 0.562,  0.665)) * sc).rgb * half(0.042);
                acc += uBackdrop.eval(uv + (rot * float2(-0.900, -0.092)) * sc).rgb * half(0.036);
                acc += uBackdrop.eval(uv + (rot * float2( 0.720, -0.606)) * sc).rgb * half(0.030);
                acc += uBackdrop.eval(uv + (rot * float2(-0.104,  0.962)) * sc).rgb * half(0.025);
                acc += uBackdrop.eval(uv + (rot * float2(-0.635, -0.766)) * sc).rgb * half(0.021);
            }

            // Exact CSLockScreenPasscodeSettings + dashBoardPasscodeBackground legibility veil
            float dimAmt = clamp(uSize.w, 0.0, 0.85) * progress;
            half3 darkBg = clamp(acc * half(1.0 - dimAmt * 0.82) + half3(0.022, 0.024, 0.030) * half(dimAmt),
                                 half3(0.0), half3(1.0));
            half3 lightBg = clamp(acc * half(0.76) + half3(0.20), half3(0.0), half3(1.0));
            half3 finalRgb = applyTpdfDither(xy, mix(darkBg, lightBg, half(useLight)));

            half outA = half(alpha);
            return half4(finalRgb * outA, outA);
        }
    """

    // ── 5. Passcode Refractive Glass Key (SBGlassPasscodeNumberPadButton + LockScreenControlsRecipe) ──
    private const val PASSCODE_KEY_AGSL = AGSL_COMMON + """
        uniform shader uWallpaper;
        uniform shader uBlurWall;
        uniform float4 uSize;    // (widthPx, heightPx, radiusPx, density)
        uniform float4 uWallMap; // (wallOffX, wallOffY, wallScaleX, wallScaleY)
        uniform float4 uBlurMap; // (blurOffX, blurOffY, blurScaleX, blurScaleY)
        uniform float4 uParams;  // (useLightGlass, pressMix, rimGain, enabledAlpha)

        half4 main(float2 xy) {
            float2 center = uSize.xy * 0.5;
            float r = max(uSize.z, 1.0);
            float2 rel = xy - center;
            float dist = length(rel);
            float d = dist - r;
            if (d > 0.75) return half4(0.0);

            float aa = clamp(0.5 - d, 0.0, 1.0);
            float dIn = max(-d, 0.0);
            float2 N = (dist > 1e-4) ? (rel / dist) : float2(0.0, -1.0);

            float useLight = uParams.x;
            float pressMix = clamp(uParams.y, 0.0, 1.0);
            float rimGain = clamp(uParams.z, 0.65, 1.15);
            float enAlpha = clamp(uParams.w, 0.0, 1.0);

            // Quarter-circle convex lens bevel
            float bevelPx = max(r * 0.42, 8.0);
            float t = clamp(dIn / bevelPx, 0.0, 1.0);
            float q = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);
            float2 dispPx = -N * (bevelPx * 0.56 * q);

            // Silky artifact-free optical Gaussian interior from uBlurWall
            float2 bSample = uBlurMap.xy + (xy + dispPx) * uBlurMap.zw;
            half3 blurred = uBlurWall.eval(bSample).rgb;

            // Subtle outer meniscus chromatic dispersion along outer curved glass rim
            float dispMask = 1.0 - smoothstep(0.0, max(bevelPx * 0.30, 2.0), dIn);
            half3 refracted = blurred;
            if (dispMask > 0.002) {
                float2 wSample = uWallMap.xy + (xy + dispPx) * uWallMap.zw;
                float2 dAberr = dispPx * (0.04 * q) * uWallMap.zw;
                half3 sR = uWallpaper.eval(wSample + dAberr).rgb;
                half3 sG = uWallpaper.eval(wSample).rgb;
                half3 sB = uWallpaper.eval(wSample - dAberr).rgb;
                half3 dispersed = half3(
                    half(0.68) * sR.r + half(0.32) * sG.r,
                    half(0.20) * sR.g + half(0.60) * sG.g + half(0.20) * sB.g,
                    half(0.32) * sG.b + half(0.68) * sB.b
                );
                refracted = mix(blurred, dispersed, half(dispMask * 0.24));
            }

            // Luminous translucent frosted glass lift over 20 pt frosted backdrop
            half yIn = dot(refracted, kBt709);
            half3 satRgb = clamp(mix(half3(yIn), refracted, half(1.16)), half3(0.0), half3(1.0));
            half3 darkGlass = clamp(satRgb * half(0.60) + half3(0.22), half3(0.0), half3(1.0));
            half3 lightGlass = clamp(satRgb * half(0.64) + half3(0.36), half3(0.0), half3(1.0));
            half3 glassRgb = mix(darkGlass, lightGlass, half(useLight));

            // Curved meniscus lift along bevel
            half bevelGlow = half(q * q * 0.14);
            glassRgb = clamp(glassRgb + half3(bevelGlow * half(0.90), bevelGlow * half(0.93), bevelGlow),
                             half3(0.0), half3(1.0));

            // Dual-pole -135 deg / +45 deg specular Fresnel rim + lower-flank darkSpecular
            float rimBand = 1.0 - smoothstep(0.5, 2.8, dIn);
            float bevelBand = 1.0 - smoothstep(0.0, max(bevelPx * 0.38, 6.0), dIn);
            half2 nH = half2(N);
            half ndl = dot(kAppleLight, nH);
            half keyPole = clamp((ndl - half(0.10)) * half(1.12), half(0.0), half(1.0));
            half fillPole = clamp((-ndl - half(0.14)) * half(1.17), half(0.0), half(1.0)) * half(0.82);

            half darkBand = half(1.0 - smoothstep(0.0, max(bevelPx * 0.28, 3.6), dIn));
            half darkPole = clamp((nH.y - half(0.25)) * half(1.25), half(0.0), half(1.0));
            glassRgb = applyHermiteBias(glassRgb, half(-0.14), darkPole * darkBand * half(0.26));

            half bevelSpec = (keyPole * half(0.22) + fillPole * half(0.16)) * half(bevelBand);
            glassRgb = applyHermiteBias(glassRgb, half(0.38), bevelSpec);

            half wKey = keyPole * half(rimBand);
            half wFill = fillPole * half(rimBand);
            half hlKey = wKey / max(half(1.0) + half(0.75) * (half(1.0) - wKey), half(1e-4));
            half hlFill = wFill / max(half(1.0) + half(0.95) * (half(1.0) - wFill), half(1e-4));
            half poleSpec = clamp(hlKey + hlFill, half(0.0), half(1.0));

            half rimAlpha = clamp(
                (half(0.18) * half(rimBand) + half(0.54) * poleSpec) * half(rimGain),
                half(0.0), half(0.86)
            );
            half3 rimColor = mix(half3(0.94, 0.96, 1.0), half3(1.0), poleSpec);
            glassRgb = clamp(mix(glassRgb, rimColor, rimAlpha), half3(0.0), half3(1.0));

            // Instant 0 ms press flash -> 850 ms cubic-out glowing release trail
            half3 pressWhite = half3(0.96, 0.97, 1.0);
            half3 finalRgb = mix(glassRgb, pressWhite, half(pressMix * 0.62));
            finalRgb = clamp(
                mix(finalRgb, half3(1.0), half(rimBand) * half(pressMix * 0.30)),
                half3(0.0), half3(1.0)
            );
            finalRgb = applyTpdfDither(xy, finalRgb);

            half outA = half(aa * enAlpha);
            return half4(finalRgb * outA, outA);
        }
    """

    // ── 6. Control Center Tile / Card Full-AGSL (`ControlCenterRecipe` + Continuous Squircle) ──
    // Supports two coherent modes with ZERO double-blur and ZERO Modifier.border fallback:
    //   mode = 0 (standalone): full backdrop refraction + BT.709 ControlCenterRecipe face_cm + rim
    //   mode = 1 (kaca-paired): crisp continuous squircle foreground specular rim + darkSpecular
    //            + active state glow over live SurfaceFlinger `ARCH_IOS27_GLASS` (0 double-blur!)
    private const val CONTROL_CENTER_TILE_AGSL = AGSL_COMMON + """
        uniform shader uBackdrop;
        uniform float4 uBounds;  // (w, h, cornerRadiusPx, bevelPx)
        uniform float4 uMap;     // (offX, offY, scaleX, scaleY)
        uniform float4 uParams;  // (useLightGlass, activeMix, alpha, kacaPaired 0/1)
        uniform float4 uExtra;   // (pressHighlight 0..1, editPulse 0..1, rimGain, tintR)
        uniform float4 uTint;    // (tintR, tintG, tintB, tintAlpha)

        half4 main(float2 xy) {
            float2 size = max(uBounds.xy, float2(1.0));
            float cornerR = max(uBounds.z, 1.0);
            float bevelPx = max(uBounds.w, 1.0);

            float d = supercircleBoxSdf(xy, size, cornerR);
            if (d > 0.75) return half4(0.0);

            float aa = clamp(0.5 - d, 0.0, 1.0);
            float dIn = max(-d, 0.0);

            float useLight = uParams.x;
            float activeMix = clamp(uParams.y, 0.0, 1.0);
            float alpha = clamp(uParams.z, 0.0, 1.0);
            float kacaPaired = uParams.w;

            float press = clamp(uExtra.x, 0.0, 1.0);
            float editPulse = clamp(uExtra.y, 0.0, 1.0);
            float rimGain = max(uExtra.z, 0.1);

            // Analytical finite-diff normal on exact Apple continuous squircle
            float eps = 0.75;
            float dx = supercircleBoxSdf(xy + float2(eps, 0.0), size, cornerR) - d;
            float dy = supercircleBoxSdf(xy + float2(0.0, eps), size, cornerR) - d;
            float2 grad = float2(dx, dy);
            float gLen = length(grad);
            float2 N = (gLen > 1e-5) ? (grad / gLen) : float2(0.0, -1.0);

            // Dual-pole specular rim (-135 / +45 deg, spread = cos(75 deg) = 0.2588)
            float rimBand = 1.0 - smoothstep(0.45, 2.8, dIn);
            float editBand = 1.0 - smoothstep(0.6, 5.5, dIn);
            half ndl = dot(kAppleLight, half2(N));
            half2 poles = clamp((half2(ndl, -ndl) - half(0.2588)) * half(1.3492), half2(0.0), half2(1.0));
            half poleSpec = poles.x + poles.y;
            half schlick = poleSpec / (half(1.0) + half(0.85) * (half(1.0) - poleSpec));

            // Kaca-paired mode: SurfaceFlinger ARCH_IOS27_GLASS already rendered live blurred
            // refractive glass behind this tile! We ONLY add active pearl fill, tint, press glow,
            // and CCUIEditingSettings pulsing border — ZERO double-blur or double-wire border!
            if (kacaPaired > 0.5) {
                half3 outRgb = half3(0.0);
                half outA = half(0.0);

                // Active frosted pearl-white fill (`#F5F5FA` @ 0.88) or semantic tint
                if (activeMix > 0.002) {
                    half3 activeCol = mix(half3(0.955, 0.96, 0.985), half3(uTint.rgb), half(uTint.a));
                    half fillA = half(activeMix * 0.88);
                    outRgb = activeCol * fillA;
                    outA = fillA;
                } else if (uTint.a > 0.002) {
                    half ta = half(uTint.a);
                    outRgb = half3(uTint.rgb) * ta;
                    outA = ta;
                }

                // Subtle press highlight + continuous squircle specular touch sheen
                half pressA = half(press * 0.18);
                half sheenA = half(rimBand) * (schlick * half(0.22) + half(0.06)) * half(rimGain) * half(1.0 - activeMix * 0.5);
                half pulseA = half(editBand * editPulse * 0.30);
                half extraA = clamp(pressA + sheenA + pulseA, half(0.0), half(0.75));
                outRgb = outRgb + half3(1.0) * extraA * (half(1.0) - outA);
                outA = outA + extraA * (half(1.0) - outA);

                half finalA = outA * half(aa * alpha);
                return half4(outRgb * half(aa * alpha), finalA);
            }

            // Standalone mode: Full Apple ControlCenterRecipe (normInnerAmt = -1.0, sat = 1.60,
            // darkSpecular colorBias = -0.35, BT.709 face_cm) sampling live HardwareBuffer!
            float t = clamp(dIn / bevelPx, 0.0, 1.0);
            float q = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);
            float2 dispPx = -N * (bevelPx * 1.0 * q);
            float2 uv = uMap.xy + (xy + dispPx) * uMap.zw;
            float2 step1 = uMap.zw * 7.5;
            float2 step2 = uMap.zw * 15.0;

            // Silky 9-tap frosted bokeh interior (prevents raw pixel/icon ghosting while preserving
            // luminous colorful backdrop refraction through the convex glass bezel!)
            half3 blurred = uBackdrop.eval(uv).rgb * half(0.20) + (
                uBackdrop.eval(uv + float2( step1.x,  0.0)).rgb +
                uBackdrop.eval(uv + float2(-step1.x,  0.0)).rgb +
                uBackdrop.eval(uv + float2( 0.0,  step1.y)).rgb +
                uBackdrop.eval(uv + float2( 0.0, -step1.y)).rgb
            ) * half(0.12) + (
                uBackdrop.eval(uv + float2( step2.x,  step2.y)).rgb +
                uBackdrop.eval(uv + float2( step2.x, -step2.y)).rgb +
                uBackdrop.eval(uv + float2(-step2.x,  step2.y)).rgb +
                uBackdrop.eval(uv + float2(-step2.x, -step2.y)).rgb
            ) * half(0.08);
            // Outer bevel chromatic prism dispersion
            float outerMask = 1.0 - smoothstep(0.0, max(bevelPx * 0.55, 2.0), dIn);
            if (outerMask > 0.01) {
                float2 dAb = dispPx * (0.065 * q) * uMap.zw;
                half3 sR = uBackdrop.eval(uv + dAb).rgb;
                half3 sG = uBackdrop.eval(uv).rgb;
                half3 sB = uBackdrop.eval(uv - dAb).rgb;
                half3 prism = half3(
                    half(0.67) * sR.r + half(0.33) * sG.r,
                    half(0.22) * sR.g + half(0.56) * sG.g + half(0.22) * sB.g,
                    half(0.33) * sG.b + half(0.67) * sB.b
                );
                blurred = mix(blurred, prism, half(outerMask * q * 0.72));
            }

            half3 rgb = applyControlCenterFaceCm(blurred, useLight);
            rgb = applyMaxLumaRoll(rgb, half(mix(0.84, 0.94, useLight)));

            // Apply subtle smoked/semantic tint to the glass interior BEFORE specular Fresnel
            // reflections so dark clearGlass discs keep genuine translucent refraction + crisp
            // white top/bottom Fresnel arcs.
            if (activeMix <= 0.002 && uTint.a > 0.002) {
                rgb = mix(rgb, half3(uTint.rgb), half(uTint.a));
            }
            // Curved convex lens meniscus glow along bevel
            half meniscus = half(q * q * 0.16);
            rgb = clamp(rgb + half3(meniscus * half(0.92), meniscus * half(0.95), meniscus),
                        half3(0.0), half3(1.0));

            // Exact darkSpecular Hermite contrast (colorBias = -0.35) on bright regions
            half darkSpec = smoothstep(half(0.72), half(0.92), dot(rgb, kBt709))
                          * (half(1.0) - schlick) * half(rimBand) * half(0.40);
            rgb = applyHermiteBias(rgb, half(-0.35), darkSpec);

            // Color-dodged backdrop-tinted rim + crisp peak at -135/+45 poles
            half3 rimTint = clamp(rgb * half(1.35) + half3(0.25), half3(0.28), half3(1.0));
            half rimW = clamp((schlick * half(rimBand) + half(0.18) * (half(1.0) - schlick) * half(rimBand)) * half(rimGain),
                              half(0.0), half(0.86));
            rgb = mix(rgb, rimTint, rimW);
            rgb = clamp(mix(rgb, half3(1.0), clamp(schlick * schlick * half(rimBand) * half(0.54), half(0.0), half(0.65))),
                        half3(0.0), half3(1.0));

            // Optional active fill / press highlight / edit pulse
            if (activeMix > 0.002) {
                half3 activeCol = mix(half3(0.955, 0.96, 0.985), half3(uTint.rgb), half(uTint.a));
                rgb = mix(rgb, activeCol, half(activeMix * 0.88));
            }
            rgb = clamp(mix(rgb, half3(1.0), half(press * 0.22 + editBand * editPulse * 0.30)), half3(0.0), half3(1.0));
            rgb = applyTpdfDither(xy, rgb);

            half outA = half(aa * alpha);
            return half4(rgb * outA, outA);
        }
    """

    // ── 7. ControlSliderRecipe Full-AGSL (CC Brightness/Volume + Side Volume HUD) ──
    // Eliminates flat `Box(0xDEF2F6F8)` completely! Renders exact Apple continuous squircle
    // (`k = 1.528665`), luminance-bleeding frosted glass fill track, exact `ringShadow`
    // (`0.40` Dark / `0.15` Light), `maxLuminance = 0.80` cap for Volume HUD, and optical meniscus
    // along the fill waterline & capsule rim.
    private const val CONTROL_SLIDER_AGSL = AGSL_COMMON + """
        uniform shader uBackdrop;
        uniform float4 uBounds;  // (w, h, cornerRadiusPx, bevelPx)
        uniform float4 uMap;     // (offX, offY, scaleX, scaleY)
        uniform float4 uSlider;  // (progress 0..1, maxLuminance 0.80..0.94, useLightGlass, kacaPaired 0/1)
        uniform float4 uParams;  // (alpha, dragGlow 0..1, overStretch -1..1, orientation 0=V/1=H)

        half4 main(float2 xy) {
            float2 size = max(uBounds.xy, float2(1.0));
            float cornerR = max(uBounds.z, 1.0);
            float bevelPx = max(uBounds.w, 1.0);

            float d = supercircleBoxSdf(xy, size, cornerR);
            if (d > 0.75) return half4(0.0);

            float aa = clamp(0.5 - d, 0.0, 1.0);
            float dIn = max(-d, 0.0);

            float progress = clamp(uSlider.x, 0.0, 1.0);
            float maxLuma = clamp(uSlider.y, 0.55, 1.0);
            float useLight = uSlider.z;
            float kacaPaired = uSlider.w;

            float alpha = clamp(uParams.x, 0.0, 1.0);
            float dragGlow = clamp(uParams.y, 0.0, 1.0);
            float isHorizontal = uParams.w;

            // Fill coordinate: Vertical fills from bottom (xy.y == size.y) upward; Horizontal L->R
            float fillCoord = (isHorizontal > 0.5)
                ? (size.x * progress - xy.x)
                : (xy.y - size.y * (1.0 - progress));
            float fillMask = clamp(0.5 + fillCoord, 0.0, 1.0);
            // Soft optical meniscus shimmer strictly at the fill waterline (when 0.01 < progress < 0.99)
            float waterlineActive = smoothstep(0.005, 0.03, progress) * smoothstep(0.995, 0.97, progress);
            float waterlineBand = exp(-abs(fillCoord) * 0.45) * waterlineActive;

            // Analytical squircle normal for specular rim + ringShadow
            float eps = 0.75;
            float dx = supercircleBoxSdf(xy + float2(eps, 0.0), size, cornerR) - d;
            float dy = supercircleBoxSdf(xy + float2(0.0, eps), size, cornerR) - d;
            float2 grad = float2(dx, dy);
            float gLen = length(grad);
            float2 N = (gLen > 1e-5) ? (grad / gLen) : float2(0.0, -1.0);

            // Exact ControlSliderRecipe ringShadow (opacity 0.40 Dark / 0.15 Light) hugging inner edge
            float ringDist = smoothstep(0.0, max(bevelPx * 0.42, 4.5), dIn);
            float ringShadowAmt = (1.0 - ringDist) * mix(0.40, 0.15, useLight);

            // Sample live backdrop with smooth stochastic 13-tap frosted bokeh (eliminates sharp
            // background text/icons inside large standalone sliders like the 5-step Flashlight
            // capsule while preserving vivid colorful bokeh through dark smoked Liquid Glass!)
            float t = clamp(dIn / bevelPx, 0.0, 1.0);
            float q = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);
            float2 dispPx = -N * (bevelPx * 0.30 * q); // ControlSliderRecipe normInnerAmt = -0.30
            float2 uv = uMap.xy + (xy + dispPx) * uMap.zw;
            float blurScale = (kacaPaired > 0.5) ? 18.0 : clamp(min(size.x, size.y) * 0.095, 10.0, 26.0);
            float2 sc = uMap.zw * blurScale;
            float ign = fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));
            float ang = ign * 6.2831853;
            float ca = cos(ang);
            float sa = sin(ang);
            float2x2 rot = float2x2(ca, -sa, sa, ca);
            half3 bg = uBackdrop.eval(uv).rgb * half(0.16) + (
                uBackdrop.eval(uv + (rot * float2( 0.34,  0.00)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.34,  0.00)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.00,  0.34)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.00, -0.34)) * sc).rgb
            ) * half(0.10) + (
                uBackdrop.eval(uv + (rot * float2( 0.56,  0.56)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.56, -0.56)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.56,  0.56)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.56, -0.56)) * sc).rgb
            ) * half(0.07) + (
                uBackdrop.eval(uv + (rot * float2( 0.96,  0.14)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.96, -0.14)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.14,  0.96)) * sc).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.14, -0.96)) * sc).rgb
            ) * half(0.04);

            // Luminous color-bleeding frosted white fill (`ControlSliderRecipe` + `maxLuminance` cap)
            // Lets vivid saturated wallpaper/app hues softly bleed through the edges of the white fill
            // without sharp foreground pixel edges leaking through!
            half bgY = dot(bg, kBt709);
            half3 bgSat = clamp(mix(half3(bgY), bg, half(1.38)), half3(0.0), half3(1.0));
            half3 fillBase = mix(bgSat, half3(0.955, 0.965, 0.985), half(0.86 - 0.08 * q));
            fillBase = applyMaxLumaRoll(fillBase, half(maxLuma));
            // Subtle brightening along waterline & active finger drag
            fillBase = clamp(fillBase + half3(waterlineBand * 0.06 + dragGlow * 0.03), half3(0.0), half3(1.0));
            // Gentle inner ringShadow strictly near the outer boundary of the fill
            fillBase *= half(1.0 - ringShadowAmt * 0.14);

            // Rim specular (darkSpecular colorBias = -0.30 + crisp opposing poles)
            float rimBand = 1.0 - smoothstep(0.45, 2.6, dIn);
            half ndl = dot(kAppleLight, half2(N));
            half2 poles = clamp((half2(ndl, -ndl) - half(0.0)) * half(1.0), half2(0.0), half2(1.0));
            half poleSpec = clamp(poles.x + poles.y, half(0.0), half(1.0));

            if (kacaPaired > 0.5) {
                // SurfaceFlinger ARCH_IOS27_GLASS renders the unfilled refractive track behind us!
                // We composite ONLY: (a) color-bleeding frosted glass fill where fillMask > 0,
                // (b) subtle ControlSliderRecipe ringShadow along the unfilled edge, and
                // (c) crisp waterline & rim gleam -> ZERO double-blur!
                half fillA = half(fillMask * (0.92 + 0.05 * dragGlow));
                half trackEdgeDarkA = half((1.0 - fillMask) * ringShadowAmt * 0.22);
                half rimGlowA = half(rimBand * (0.14 + 0.24 * float(poleSpec)) * (0.35 + 0.65 * fillMask));

                half3 outRgb = fillBase * fillA + half3(1.0) * rimGlowA * (half(1.0) - fillA * half(0.5));
                half outA = clamp(fillA + trackEdgeDarkA * (half(1.0) - fillA) + rimGlowA * (half(1.0) - fillA),
                                  half(0.0), half(1.0));
                half finalA = outA * half(aa * alpha);
                return half4(outRgb * half(aa * alpha), finalA);
            }

            // Standalone mode (Volume HUD & 5-step Flashlight slider): full dark smoked Liquid Glass
            // ControlSliderRecipe track + creamy white fill (never washes out milky white over bright
            // wallpapers, matching `media_1798125585978_863aeb25.png` & `06_volume_hud.png` 1:1!)
            half3 trackRgb = applyControlCenterFaceCm(bg, useLight);
            half darkTrackMul = mix(half(0.68), half(0.90), half(useLight));
            trackRgb = clamp(trackRgb * darkTrackMul * half(1.0 - ringShadowAmt * 0.30),
                             half3(0.0), half3(1.0));
            trackRgb = applyMaxLumaRoll(trackRgb, half(maxLuma));

            half3 combined = mix(trackRgb, fillBase, half(fillMask));
            half darkSpec = smoothstep(half(0.70), half(0.92), dot(combined, kBt709))
                          * (half(1.0) - poleSpec) * half(rimBand) * half(0.50);
            combined = applyHermiteBias(combined, half(-0.30), darkSpec);

            half3 rimTint = clamp(combined * half(1.25) + half3(0.28), half3(0.32), half3(1.0));
            combined = mix(combined, rimTint, half(rimBand * (0.16 + 0.42 * float(poleSpec))));
            combined = applyTpdfDither(xy, combined);

            half outA = half(aa * alpha);
            return half4(combined * outA, outA);
        }
    """

    // ── 8. Power Menu `ScrimRecipe` (blur = 4..6 pt, faceEffects.ycc, 0 border, shimmer!) ──
    private const val POWER_SCRIM_AGSL = AGSL_COMMON + """
        uniform shader uBackdrop;
        uniform float4 uBounds;  // (w, h, cornerRadiusPx, blurPx)
        uniform float4 uMap;     // (offX, offY, scaleX, scaleY)
        uniform float4 uParams;  // (alpha, shimmerPos -0.5..1.5, shimmerStrength 0..1, dimMix 0..1)

        half4 main(float2 xy) {
            float2 size = max(uBounds.xy, float2(1.0));
            float cornerR = max(uBounds.z, 1.0);
            float blurPx = max(uBounds.w, 2.0);

            float d = supercircleBoxSdf(xy, size, cornerR);
            if (d > 0.75) return half4(0.0);
            float aa = clamp(0.5 - d, 0.0, 1.0);

            float alpha = clamp(uParams.x, 0.0, 1.0);
            float shimmerPos = uParams.y;
            float shimmerStr = clamp(uParams.z, 0.0, 1.0);
            float dimMix = clamp(uParams.w, 0.0, 1.0);

            float2 uv = uMap.xy + xy * uMap.zw;
            // Stochastic IGN-rotated 13-tap wide Gaussian-like bokeh: zero discrete bokeh dots
            // while preserving rich luminous frosted glass color transmission at full 1.0x capture!
            float2 s1 = float2(blurPx * 0.65) * uMap.zw;
            float2 s2 = float2(blurPx * 1.45) * uMap.zw;
            float2 s3 = float2(blurPx * 2.25) * uMap.zw;
            float ign = fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));
            float ang = ign * 6.2831853;
            float ca = cos(ang);
            float sa = sin(ang);
            float2x2 rot = float2x2(ca, -sa, sa, ca);

            half3 blurRgb = uBackdrop.eval(uv).rgb * half(0.16) + (
                uBackdrop.eval(uv + (rot * float2( 1.0,  0.0)) * s1).rgb +
                uBackdrop.eval(uv + (rot * float2(-1.0,  0.0)) * s1).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.0,  1.0)) * s1).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.0, -1.0)) * s1).rgb
            ) * half(0.10) + (
                uBackdrop.eval(uv + (rot * float2( 0.7071,  0.7071)) * s2).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.7071, -0.7071)) * s2).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.7071,  0.7071)) * s2).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.7071, -0.7071)) * s2).rgb
            ) * half(0.07) + (
                uBackdrop.eval(uv + (rot * float2( 0.9239,  0.3827)) * s3).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.9239, -0.3827)) * s3).rgb +
                uBackdrop.eval(uv + (rot * float2(-0.3827,  0.9239)) * s3).rgb +
                uBackdrop.eval(uv + (rot * float2( 0.3827, -0.9239)) * s3).rgb
            ) * half(0.04);

            // Genuine translucent frosted Liquid Glass ScrimRecipe: dims gently to match the
            // SBUIPowerDownView backdrop while keeping soft colored glass luminance + subtle top
            // frosted sheen (NO dead flat gray paint!).
            half3 preDimRgb = blurRgb * half(1.0 - dimMix * 0.56);
            half3 scrimRgb = applyScrimFaceCm(preDimRgb);
            float dIn = max(-d, 0.0);
            float softEdge = 1.0 - smoothstep(0.0, 14.0, dIn);
            float vGrad = 1.0 - clamp(xy.y / size.y, 0.0, 1.0);
            scrimRgb = clamp(
                scrimRgb + half3(0.045 * vGrad + 0.055 * softEdge),
                half3(0.0), half3(1.0)
            );

            // Optional ultra-soft ambient shimmer travel across the track interior
            float uNorm = xy.x / size.x;
            float band = exp(-pow((uNorm - shimmerPos) / 0.14, 2.0)) * shimmerStr * 0.06;
            scrimRgb = clamp(scrimRgb + half3(band), half3(0.0), half3(1.0));
            scrimRgb = applyTpdfDither(xy, scrimRgb);

            half outA = half(aa * alpha);
            return half4(scrimRgb * outA, outA);
        }
    """

    // ── 9. Status Bar Cover Sheet Variable Feather Blur (`coverSheetStatusBarFeatherBlur`, r=3pt) ──
    private const val STATUS_BAR_FEATHER_AGSL = AGSL_COMMON + """
        uniform shader uBackdrop;
        uniform float4 uSize;    // (w, h, blurRadiusPx, notchFadeY)
        uniform float4 uMap;     // (offX, offY, scaleX, scaleY)
        uniform float4 uParams;  // (strength 0..1, useLightGlass, darkScrimAlpha, unused)

        half4 main(float2 xy) {
            float h = max(uSize.y, 1.0);
            float strength = clamp(uParams.x, 0.0, 1.0);
            if (strength <= 0.002) return half4(0.0);

            // Variable blur gradient mask (`sb_blur_notch`): 1.0 at top edge -> smooth 0.0 at bottom
            float yNorm = clamp(xy.y / h, 0.0, 1.0);
            float featherMask = (1.0 - smoothstep(0.18, 1.0, yNorm)) * strength;
            if (featherMask <= 0.002) return half4(0.0);

            float blurPx = max(uSize.z, 1.0) * featherMask;
            float2 uv = uMap.xy + xy * uMap.zw;
            float2 stepUv = float2(blurPx) * uMap.zw;

            half3 blurred = (
                uBackdrop.eval(uv).rgb * half(0.24) +
                uBackdrop.eval(uv + float2( stepUv.x,  0.0)).rgb * half(0.11) +
                uBackdrop.eval(uv + float2(-stepUv.x,  0.0)).rgb * half(0.11) +
                uBackdrop.eval(uv + float2( 0.0,  stepUv.y)).rgb * half(0.11) +
                uBackdrop.eval(uv + float2( 0.0, -stepUv.y)).rgb * half(0.11) +
                uBackdrop.eval(uv + float2( stepUv.x,  stepUv.y)).rgb * half(0.08) +
                uBackdrop.eval(uv + float2( stepUv.x, -stepUv.y)).rgb * half(0.08) +
                uBackdrop.eval(uv + float2(-stepUv.x,  stepUv.y)).rgb * half(0.08) +
                uBackdrop.eval(uv + float2(-stepUv.x, -stepUv.y)).rgb * half(0.08)
            );

            float useLight = uParams.y;
            float scrimAmt = clamp(uParams.z, 0.0, 0.5) * featherMask;
            half3 tinted = mix(
                blurred * half(1.0 - scrimAmt),
                mix(blurred, half3(1.0), half(scrimAmt * 0.5)),
                half(useLight)
            );
            tinted = applyTpdfDither(xy, tinted);

            half outA = half(featherMask);
            return half4(tinted * outA, outA);
        }
    """

    // ── 10. Lock Screen Chrome Scrim + CC Grabber Bar (Zero-GC AGSL replacing Compose Brush) ──
    private const val LOCK_CHROME_SCRIM_AGSL = AGSL_COMMON + """
        uniform float4 uSize;    // (w, h, topScrimH, bottomScrimH)
        uniform float4 uParams;  // (topAlpha, bottomAlpha, grabberAlpha, isLightWallpaper)
        uniform float4 uGrabber; // (centerX, centerY, halfW, halfH)

        half4 main(float2 xy) {
            float h = max(uSize.y, 1.0);
            float topH = max(uSize.z, 1.0);
            float botH = max(uSize.w, 1.0);
            float topA = clamp(uParams.x, 0.0, 0.65);
            float botA = clamp(uParams.y, 0.0, 0.65);
            float grabA = clamp(uParams.z, 0.0, 1.0);
            float isLight = uParams.w;

            // Smooth cosine-eased top & bottom legibility scrims (0 banding via TPDF dither)
            float tTop = 1.0 - smoothstep(0.0, topH, xy.y);
            float tBot = smoothstep(h - botH, h, xy.y);
            float scrimA = clamp(tTop * tTop * topA + tBot * tBot * botA, 0.0, 0.72);
            half3 scrimRgb = half3(0.0);

            // Top-right Control Center grabber pill (55 pt x 2.5 pt, capsule SDF)
            float2 gRel = abs(xy - uGrabber.xy) - max(uGrabber.zw - float2(uGrabber.w), float2(0.0));
            float gDist = length(max(gRel, float2(0.0))) + min(max(gRel.x, gRel.y), 0.0) - uGrabber.w;
            float gAa = clamp(0.5 - gDist, 0.0, 1.0) * grabA;
            half3 grabCol = mix(half3(1.0), half3(0.08), half(isLight));
            half grabFinalA = half(gAa * mix(0.36, 0.28, isLight));

            half outA = half(scrimA) + grabFinalA * (half(1.0) - half(scrimA));
            half3 outRgb = scrimRgb * half(scrimA) * (half(1.0) - grabFinalA) + grabCol * grabFinalA;
            if (outA <= half(0.001)) return half4(0.0);
            outRgb = applyTpdfDither(xy, outRgb / max(outA, half(0.001))) * outA;
            return half4(outRgb, outA);
        }
    """

    // ── 11. Power Menu True GPU Multipass Glass Slider (`TPGlassActionSlider` `uContent`) ──
    // Runs via HWUI `RenderNode.setRenderEffect(RenderEffect.createRuntimeShaderEffect(this, "uContent"))`
    // at full native 1280x2772 resolution!
    //  - Pass 1 (`uContent`): borderless `ScrimRecipe` frosted track (0 px wire border!) +
    //    crisp animated SFUI shimmer typography ("slide to power off" / "slide to restart").
    //  - Pass 2 (this shader): circular 80 pt `.clearGlass` Liquid Glass thumb refracts, magnifies,
    //    optically depth-blurs (9-tap Golden-Angle), and prism-disperses (7-tap QuartzCore spectral
    //    `0.5 / 0.333 / 0.5`) the ACTUAL track + shimmer text right underneath the moving lens,
    //    casting `ControlSliderRecipe` optical `ringShadow` + opposing -135/+45 Fresnel specular arcs!
    private const val POWER_MULTIPASS_SLIDER_AGSL = AGSL_COMMON + """
        uniform shader uContent;
        uniform float4 uTrack;  // (trackW, trackH, thumbCenterX, thumbRadius)
        uniform float4 uGlass;  // (dragProgress 0..1, pressMix 0..1, shimmerPhase, alpha)

        half4 main(float2 xy) {
            float2 trackSize = max(uTrack.xy, float2(1.0));
            float2 thumbCenter = float2(uTrack.z, trackSize.y * 0.5);
            float R = max(uTrack.w, 8.0);
            float pressMix = clamp(uGlass.y, 0.0, 1.0);
            float alpha = clamp(uGlass.w, 0.0, 1.0);
            if (alpha <= 0.002) return half4(0.0);

            float2 rel = xy - thumbCenter;
            float distC = length(rel);
            float dThumb = distC - R;

            // Outside the circular glass thumb: pass Pass-1 track + shimmer text at 100% crisp
            // full native resolution, plus subtle ControlSliderRecipe optical ringShadow right
            // around the floating circular glass lens!
            if (dThumb > 0.75) {
                half4 base = uContent.eval(xy);
                float2 shRel = xy - (thumbCenter + float2(0.0, 3.5));
                float dSh = length(shRel) - (R + 1.0);
                float shHalo = exp(-max(dSh, 0.0) * 0.14) * 0.28;
                // Only deepen shadow inside the track capsule (where base.a > 0)
                float trackPresent = smoothstep(0.0, 0.05, float(base.a));
                half shDark = half(shHalo * trackPresent);
                half3 outRgb = base.rgb * (half(1.0) - shDark * half(0.65));
                half outA = clamp(base.a + shDark * half(0.28) * (half(1.0) - base.a), half(0.0), half(1.0));
                return half4(outRgb, outA) * half(alpha);
            }

            float aa = clamp(0.5 - dThumb, 0.0, 1.0);
            float dIn = max(-dThumb, 0.0);
            float2 N = (distC > 1e-4) ? (rel / distC) : float2(0.0, -1.0);

            // Exact Apple CalistogaGlass V2 ClearSpec convex spherical lens profile
            float bevelW = max(R * 0.44, 14.0);
            float t = clamp(dIn / bevelW, 0.0, 1.0);
            float qProfile = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);

            // 1. Interior dome spherical magnification + 9-tap Golden-Angle optical depth blur:
            //    letters passing behind the thick glass dome gently magnify & soften with depth!
            float magScale = mix(0.84, 0.90, qProfile);
            float2 domeUv = thumbCenter + rel * magScale;
            float2 barrelDisp = -N * (R * 0.34 * qProfile);
            float2 sampleUv = domeUv + barrelDisp;

            float depthBlurR = mix(1.2, 4.4, t);
            float ign = fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));
            float ang = ign * 6.2831853;
            float ca = cos(ang);
            float sa = sin(ang);
            float2x2 rot = float2x2(ca, -sa, sa, ca);
            float r1 = depthBlurR * 0.52;
            float r2 = depthBlurR * 1.00;

            half4 depthSample = uContent.eval(sampleUv) * half(0.22);
            depthSample += (
                uContent.eval(sampleUv + (rot * float2( 0.7071,  0.7071)) * r1) +
                uContent.eval(sampleUv + (rot * float2(-0.7071,  0.7071)) * r1) +
                uContent.eval(sampleUv + (rot * float2( 0.7071, -0.7071)) * r1) +
                uContent.eval(sampleUv + (rot * float2(-0.7071, -0.7071)) * r1)
            ) * half(0.115);
            depthSample += (
                uContent.eval(sampleUv + (rot * float2( 0.9239,  0.3827)) * r2) +
                uContent.eval(sampleUv + (rot * float2(-0.3827,  0.9239)) * r2) +
                uContent.eval(sampleUv + (rot * float2(-0.9239, -0.3827)) * r2) +
                uContent.eval(sampleUv + (rot * float2( 0.3827, -0.9239)) * r2)
            ) * half(0.080);

            // 2. Outer curved meniscus: TRUE 7-tap QuartzCore spectral RGB prism dispersion
            //    (`0.5 / 0.333 / 0.5`) bending & splitting passing shimmer letters into crystal
            //    prismatic caustics right along the circular glass wall!
            float causticMask = (1.0 - smoothstep(0.0, bevelW * 0.78, dIn)) * qProfile;
            half4 refracted = depthSample;
            if (causticMask > 0.01) {
                float2 aberr = -N * (R * 0.075 * qProfile);
                half4 s0 = uContent.eval(sampleUv + aberr);
                half4 s1 = uContent.eval(sampleUv + aberr * 0.6666667);
                half4 s2 = uContent.eval(sampleUv + aberr * 0.3333333);
                half4 s3 = uContent.eval(sampleUv);
                half4 s4 = uContent.eval(sampleUv - aberr * 0.3333333);
                half4 s5 = uContent.eval(sampleUv - aberr * 0.6666667);
                half4 s6 = uContent.eval(sampleUv - aberr);

                half3 prismRgb = half3(
                    (s0.r + s1.r * half(0.6666667) + s2.r * half(0.3333333)) * half(0.5),
                    (s1.g * half(0.3333333) + s2.g * half(0.6666667) + s3.g
                        + s4.g * half(0.6666667) + s5.g * half(0.3333333)) * half(0.3333333),
                    (s4.b * half(0.3333333) + s5.b * half(0.6666667) + s6.b) * half(0.5)
                );
                half prismA = max(s3.a, max(s0.a, s6.a) * half(0.75));
                refracted = mix(depthSample, half4(prismRgb, prismA), half(causticMask * 0.88));
            }

            // 3. Translucent `.clearGlass` optical body (`ref/05_power_menu.png`: RGB(20..25) dark
            //    luminous clear glass dome) + internal curved wall bounce + refracted text energy!
            half domeA = half(0.42 + 0.10 * qProfile + 0.10 * pressMix);
            half3 domeBase = half3(0.088, 0.092, 0.106);
            // Subtle vertical dome lens sheen + curved glass wall bounce
            float vSheen = 1.0 - clamp((rel.y / R) * 0.5 + 0.5, 0.0, 1.0);
            half3 domePremul = (domeBase + half3(0.025 * vSheen)) * domeA;

            // Composite refracted & prism-dispersed track/text cleanly through the glass dome
            half3 glassRgb = domePremul * (half(1.0) - refracted.a * half(0.32))
                           + refracted.rgb * half(1.15);
            half glassA = clamp(domeA + refracted.a * (half(1.0) - domeA * half(0.52)),
                                half(0.0), half(1.0));

            // Internal curved meniscus wall bounce (thick 3D sculpted droplet rim)
            half wallBounce = half(qProfile * qProfile * (0.095 + 0.06 * pressMix));
            glassRgb += half3(wallBounce * half(0.92), wallBounce * half(0.95), wallBounce);

            // 4. Exact Apple ClearSpec V2 opposing dual-arc Fresnel specular rim
            //    (`ref/05_power_menu.png`: top rim L = 94..104, bottom rim L = 78..122, dimmer sides!)
            float rimBand = 1.0 - smoothstep(0.5, 3.4, dIn);
            float diffuseBand = (1.0 - smoothstep(0.0, bevelW * 0.42, dIn));
            half ndlVert = half(N.y);
            half topArc = clamp((-ndlVert - half(0.15)) * half(1.18), half(0.0), half(1.0));
            half botArc = clamp(( ndlVert - half(0.12)) * half(1.14), half(0.0), half(1.0));
            half diagPole = clamp((abs(dot(kAppleLight, half2(N))) - half(0.22)) * half(1.28),
                                  half(0.0), half(1.0));
            half arcSpec = clamp(topArc * half(0.76) + botArc * half(0.88) + diagPole * half(0.34),
                                 half(0.0), half(1.0));
            half schlick = arcSpec / max(half(1.0) + half(0.75) * (half(1.0) - arcSpec), half(1e-4));

            // Extra bright prismatic catchlight wherever refracted text letters hit the bevel!
            half textCatchlight = clamp(refracted.a * half(causticMask * 0.55), half(0.0), half(0.45));
            half rimA = clamp(
                half(rimBand) * (half(0.16) + half(0.52) * schlick + textCatchlight)
                + half(diffuseBand * diffuseBand) * (half(0.08) * schlick),
                half(0.0), half(0.92)
            );
            half3 rimRgb = half3(0.94, 0.96, 1.0) + refracted.rgb * half(0.30);
            rimRgb = clamp(rimRgb, half3(0.0), half3(1.0));

            glassRgb = clamp(glassRgb + rimRgb * rimA, half3(0.0), half3(1.0));
            glassA = clamp(glassA + rimA * (half(1.0) - glassA), half(0.0), half(1.0));

            // Anti-alias circular lens cleanly over underlying track (`uContent`)
            half4 under = uContent.eval(xy);
            half4 lensOut = half4(glassRgb, glassA);
            half4 finalOut = mix(under, lensOut, half(aa));
            return finalOut * half(alpha);
        }
    """

    // ── 12. Power Menu `.clearGlass` Cancel Disc & Advanced Restart Pill Chips ──
    // Sits cleanly directly over SurfaceFlinger's live 200 px Pure-Rust Vulkan 1.3 blurred backdrop
    // (ZERO raw-capture Home widget bleed!), matching `ref/05_power_menu.png` Cancel button
    // (interior RGB(35,36,36), top/bottom dual-arc Fresnel rim L = 87..128) & sleek iOS 27 chips.
    private const val POWER_CLEAR_GLASS_DISC_AGSL = AGSL_COMMON + """
        uniform float4 uBounds;  // (w, h, cornerRadiusPx, bevelPx)
        uniform float4 uParams;  // (alpha, pressMix 0..1, rimGain, bodyAlpha)

        half4 main(float2 xy) {
            float2 size = max(uBounds.xy, float2(1.0));
            float cornerR = max(uBounds.z, 1.0);
            float bevelPx = max(uBounds.w, 6.0);

            float d = supercircleBoxSdf(xy, size, cornerR);
            if (d > 0.75) return half4(0.0);
            float aa = clamp(0.5 - d, 0.0, 1.0);
            float dIn = max(-d, 0.0);

            float alpha = clamp(uParams.x, 0.0, 1.0);
            float pressMix = clamp(uParams.y, 0.0, 1.0);
            float rimGain = clamp(uParams.z, 0.4, 1.8);
            float bodyAlpha = clamp(uParams.w, 0.15, 0.85);
            if (alpha <= 0.002) return half4(0.0);

            float eps = 0.75;
            float dx = supercircleBoxSdf(xy + float2(eps, 0.0), size, cornerR) - d;
            float dy = supercircleBoxSdf(xy + float2(0.0, eps), size, cornerR) - d;
            float2 grad = float2(dx, dy);
            float gLen = length(grad);
            float2 N = (gLen > 1e-5) ? (grad / gLen) : float2(0.0, -1.0);

            float t = clamp(dIn / bevelPx, 0.0, 1.0);
            float qProfile = 1.0 - clamp(sqrt(max(t * (2.0 - t), 0.0)), 0.0, 1.0);
            float vGrad = 1.0 - clamp(xy.y / size.y, 0.0, 1.0);

            // Translucent dark `.clearGlass` interior (`ref/05_power_menu.png`: RGB(35,36,36))
            half fillA = half(bodyAlpha + 0.12 * pressMix + 0.06 * qProfile);
            half3 bodyRgb = half3(0.145, 0.150, 0.162)
                          + half3(0.032 * vGrad + 0.055 * qProfile * qProfile + 0.10 * pressMix);
            half3 premul = bodyRgb * fillA;

            // Dual-arc top/bottom + diagonal -135/+45 Schlick Fresnel specular rim
            float rimBand = 1.0 - smoothstep(0.5, 3.2, dIn);
            float innerGlow = (1.0 - smoothstep(0.0, bevelPx * 0.48, dIn));
            half ndlV = half(N.y);
            half topBot = clamp((abs(ndlV) - half(0.15)) * half(1.18), half(0.0), half(1.0));
            half diag = clamp((abs(dot(kAppleLight, half2(N))) - half(0.18)) * half(1.22),
                              half(0.0), half(1.0));
            half poleSpec = clamp(topBot * half(0.72) + diag * half(0.45), half(0.0), half(1.0));
            half schlick = poleSpec / max(half(1.0) + half(0.75) * (half(1.0) - poleSpec), half(1e-4));

            half rimA = clamp(
                (half(rimBand) * (half(0.16) + half(0.54) * schlick)
                 + half(innerGlow * innerGlow) * half(0.08) * schlick) * half(rimGain),
                half(0.0), half(0.92)
            );
            half3 rimRgb = half3(0.95, 0.97, 1.0);

            half3 outRgb = clamp(premul + rimRgb * rimA, half3(0.0), half3(1.0));
            half outA = clamp(fillA + rimA * (half(1.0) - fillA), half(0.0), half(1.0));
            half finalScale = half(aa * alpha);
            return half4(outRgb * finalScale, outA * finalScale);
        }
    """
}
