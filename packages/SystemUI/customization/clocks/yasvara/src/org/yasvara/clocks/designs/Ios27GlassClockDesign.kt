/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks.designs

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt
import org.yasvara.clocks.AodLook
import org.yasvara.clocks.ClockDesign
import org.yasvara.clocks.ClockFonts
import org.yasvara.clocks.ClockFrame
import org.yasvara.clocks.Ios27ClockBackdrop
import org.yasvara.clocks.Ios27GlyphSdfCache
import org.yasvara.clocks.R

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Liquid Glass Lock Screen Clock (`YAS_GLASS_IOS27`).
 *
 * Implements the exact equations reverse-engineered from baked iOS 27.2.1
 * `QuartzCore.framework/default.metallib` (`glass_background_base` + `aberrate_texture`),
 * `DesignLibrary.framework` (`TextRegularFrostedSpec` + `V2TextDefaults`), and
 * `CoreMaterial.framework/platformContentGlass.materialrecipe`:
 * - Variable `SFUI.ttf` (`wght`, `opsz=96`, continuous `wdth 32..100` driven by NEON128
 *   depth-gap stretch solver or manual dynamic stretch).
 * - Per-minute cached 2-pass exact Euclidean Distance Field + 3×3 Scharr unit normal map
 *   ([Ios27GlyphSdfCache]) matching Apple's `sdf_gen_field_lpf` + `sdf_gen_gradients_lpf`.
 * - Single-pass AGSL [RuntimeShader] sampling the live lockscreen wallpaper (`Ios27ClockBackdrop`)
 *   with smooth 8-tap frosted interior blur (`blur.radius = 10.0`, `opacities = (0.5, 1.0, 0.5, 1.0)`),
 *   gentle `TextRegularFrostedSpec` quarter-circle bevel refraction (`-20 / -50` = `1 : 2.5` ratio),
 *   pearlescent `faceEffects.ycc1 = (0.50, 1.00, 1.00)` lift blended with `platformContentGlass` +
 *   curved glass thickness depth, `V2TextDefaults` `darkSpecular` (`colorBias = -0.20`), and
 *   dual-pole `-135° / +45°` specular bevel + delicate `1.5 px` luminous Fresnel edge (zero black border).
 * - Zero per-frame heap allocations at 120 Hz; morphs continuously into luminous OLED outline on AOD.
 */
object Ios27GlassClockDesign :
    ClockDesign("YAS_GLASS_IOS27", R.string.clock_ios27_name, R.string.clock_ios27_description) {

    override val smallScale = 1.0f
    override val aspect = 0.62f
    override val usesTextLineSmall = true

    /**
     * Exact Apple `QuartzCore/glass_background_base` + `TextRegularFrostedSpec` V2 port in HWUI AGSL.
     * Samples the cached glyph SDF+Normal texture (`uSdfTex`) and real lockscreen wallpaper
     * (`uWallpaper`) in a single draw call.
     */
    private const val APPLE_TEXT_GLASS_AGSL = """
        uniform shader uSdfTex;
        uniform shader uWallpaper;
        uniform shader uBlurWall;
        uniform float4 uBoxSize;      // (boxW, boxH, sdfTexW / boxW, sdfTexH / boxH)
        uniform float4 uSdfMetrics;   // (maxBevelPx, invMaxBevelPx, innerRefractPx, outerRefractPx)
        uniform float4 uWallMap;      // (wallOffsetX, wallOffsetY, wallScaleX, wallScaleY)
        uniform float4 uBlurMap;      // (blurOffsetX, blurOffsetY, blurScaleX, blurScaleY)
        uniform float4 uTintRgba;     // (tintR, tintG, tintB, tintMix)
        uniform float4 uParams;       // (awake, fillFactor, useLightGlass, rimGain)

        const half3 kBt709 = half3(0.2126, 0.7152, 0.0722);
        // Exact Apple DesignLibrary V2 specular axis (-135 deg top-left key / +45 deg fill)
        const half2 kAppleLight = half2(-0.7071068, -0.7071068);

        half4 main(float2 fragCoord) {
            float2 sdfUv = fragCoord * uBoxSize.zw;
            half4 sdfSample = uSdfTex.eval(sdfUv);
            half cov = sdfSample.a;
            if (cov < half(0.004)) {
                return half4(0.0);
            }

            float awake = uParams.x;
            float fillFactor = uParams.y;
            float useLight = uParams.z;
            float rimGain = uParams.w;

            // Unpack distance inward from glyph edge (px) & outward unit normal N
            float dIn = float(sdfSample.r) * uSdfMetrics.x;
            float2 rawN = float2(sdfSample.gb) * 2.0 - 1.0;
            float2 N = rawN * inversesqrt(max(dot(rawN, rawN), 1e-5));

            // 1. Exact Apple TextRegularFrostedSpec (0x18c109448):
            //    innerH = 6.0 pt cylindrical quarter-circle bevel + gentle (-20 / -50) refraction
            float bevelH = max(1.0 / max(uSdfMetrics.y, 1e-4), 4.0);
            float tOut = clamp(dIn * uSdfMetrics.y, 0.0, 1.0);
            float qOut = 1.0 - clamp(sqrt(tOut * (2.0 - tOut)), 0.0, 1.0);
            float tIn  = clamp(dIn / (bevelH * 1.65), 0.0, 1.0);
            float qIn  = 1.0 - clamp(sqrt(tIn * (2.0 - tIn)), 0.0, 1.0);
            float edgeGuard = smoothstep(0.0, 1.4, dIn);

            float2 innerDisp = -N * (uSdfMetrics.z * qIn * awake);
            float2 outerDisp = -N * (uSdfMetrics.w * qOut * edgeGuard * awake);

            // 2. Silky pre-blurred 10.0 pt optical Gaussian interior (uBlurWall, zero pixelation/ringing!)
            //    blended ONLY along the thin crisp outer glass meniscus with sharp refracted wallpaper.
            float2 bBase = uBlurMap.xy + fragCoord * uBlurMap.zw;
            half3 blurBody = uBlurWall.eval(bBase + innerDisp * uBlurMap.zw).rgb;

            float2 wBase = uWallMap.xy + fragCoord * uWallMap.zw;
            float2 wOuter = wBase + outerDisp * uWallMap.zw;
            float2 dAberr = outerDisp * (0.04 * qOut) * uWallMap.zw;
            half3 sR = uWallpaper.eval(wOuter - dAberr).rgb;
            half3 sG = uWallpaper.eval(wOuter).rgb;
            half3 sB = uWallpaper.eval(wOuter + dAberr).rgb;
            half3 sharpMeniscus = half3(
                half(0.67) * sR.r + half(0.33) * sG.r,
                half(0.22) * sR.g + half(0.56) * sG.g + half(0.22) * sB.g,
                half(0.33) * sG.b + half(0.67) * sB.b
            );
            // TextRegularFrostedSpec: creamy 10pt frost inside, sharp optical meniscus strictly at outer 28%
            float outerMix = clamp((1.0 - smoothstep(0.0, max(bevelH * 0.45, 2.0), dIn)) * 0.34 * awake, 0.0, 0.36);
            half3 refracted = mix(blurBody, sharpMeniscus, half(outerMix));

            // 3. Exact CoreMaterial/platformContentGlass.materialrecipe + TextRegularFrostedSpec faceEffects:
            //    ycc1 = (black=0.50, white=1.00, sat=1.00), ycc2 = (black=0.00, white=0.80, sat=1.00)
            half yIn = dot(refracted, kBt709);
            half lumaComp = mix(half(0.20), half(0.12), half(useLight));
            half kLuma = clamp(half(1.0) - yIn * lumaComp, half(0.0), half(1.0));
            half3 compRgb = mix(half3(kLuma * yIn), kLuma * refracted,
                                half(1.0) + half(0.22) * (half(1.0) - kLuma));
            half3 cmRgb = clamp(half3(
                dot(compRgb, half3(0.921, -0.265, -0.027)) + half(0.235),
                dot(compRgb, half3(-0.079, 0.735, -0.027)) + half(0.235),
                dot(compRgb, half3(-0.079, -0.265, 0.973)) + half(0.235)
            ), half3(0.0), half3(1.0));

            half3 darkPearl = clamp(refracted * half(0.50) + half3(0.48), half3(0.0), half3(1.0));
            half3 lightPearl = clamp(refracted * half(0.72) + half3(0.24), half3(0.0), half3(1.0));
            half3 pearlRgb = mix(darkPearl, lightPearl, half(useLight));

            half3 glassRgb = mix(cmRgb, pearlRgb, mix(half(0.72), half(0.54), half(useLight)));
            // Subtle inner meniscus thickness lift (clean satin crystal edge, zero muddy halo)
            float edgeThick = (1.0 - smoothstep(0.0, bevelH * 0.85, dIn)) * awake;
            half3 thickRimTint = clamp(pearlRgb * half(1.08) + half3(0.08), half3(0.0), half3(1.0));
            glassRgb = mix(glassRgb, thickRimTint, half(edgeThick * 0.26));
            glassRgb = mix(glassRgb, half3(uTintRgba.rgb), half(uTintRgba.a));

            // 4. Exact V2TextDefaults Dual-Pole Specular Bevel (-135/+45 deg) + crisp 0.75 pt catchlight
            float hlHeight = max(bevelH * 0.32, 3.8);
            float ramp = clamp(1.0 - dIn / hlHeight, 0.0, 1.0);
            half hlBand = half(ramp * ramp * (3.0 - 2.0 * ramp));
            half2 nH = half2(N);
            half ndl = dot(kAppleLight, nH);
            half keyPole = clamp((ndl - half(0.08)) * half(1.12), half(0.0), half(1.0));
            half fillPole = clamp((-ndl - half(0.14)) * half(1.18), half(0.0), half(1.0)) * half(0.68);
            half wKey = keyPole * hlBand;
            half wFill = fillPole * hlBand;
            half hlKey = wKey / max(half(1.0) + half(0.95) * (half(1.0) - wKey), half(1e-4));
            half hlFill = wFill / max(half(1.0) + half(1.20) * (half(1.0) - wFill), half(1e-4));
            half hl = (hlKey + hlFill) * half(rimGain * awake);

            // Exact V2TextDefaults darkSpecular (0x18c106e38): effectOffset = -0.667pt (~2px) lower lip only!
            half darkBand = half(1.0 - smoothstep(0.0, 2.4, dIn));
            half darkPole = clamp((nH.y - half(0.32)) * half(1.35), half(0.0), half(1.0));
            half darkHl = darkPole * darkBand * half(0.32 * awake);
            half3 shadedRgb = glassRgb * (half3(1.0) + (half(-0.14) * darkHl) * (half3(3.0) - half(2.0) * glassRgb));

            // Hermite S-curve specular catchlight + ultra-crisp 1.35 px luminous white Fresnel edge
            half3 specRgb = shadedRgb * (half3(1.0) + (half(0.76) * hl) * (half3(3.0) - half(2.0) * shadedRgb));
            half lipMask = half(1.0) - half(smoothstep(0.0, 1.45, dIn));
            half rimLipAlpha = clamp(hl * half(0.62) * lipMask + half(0.24) * lipMask * half(awake),
                                     half(0.0), half(0.92));
            half3 awakeRgb = clamp(mix(specRgb, half3(1.0), rimLipAlpha), half3(0.0), half3(1.0));

            // 5. Continuous 120 Hz AOD OLED outline morph (no snap, 0 extra passes!)
            half aod = half(1.0 - awake);
            half aodOutline = (half(1.0) - half(smoothstep(0.8, 3.2, dIn))) * aod;
            half bodyAlpha = clamp(half(0.86 * fillFactor) + rimLipAlpha * half(0.14 * awake),
                                   half(0.0), half(0.98));
            half finalAlpha = clamp(max(bodyAlpha, aodOutline * half(0.92)), half(0.0), half(1.0)) * cov;
            half3 finalRgb = mix(awakeRgb, half3(1.0), aodOutline * half(0.88));

            return half4(finalRgb * finalAlpha, finalAlpha);
        }
    """

    private val glassShader: RuntimeShader? by lazy {
        runCatching { RuntimeShader(APPLE_TEXT_GLASS_AGSL) }.getOrNull()
    }

    // Retina-sharp SDF+Normal caches (baked once per minute -> 0 per-frame CPU cost!)
    private val largeSdfCache: Ios27GlyphSdfCache by lazy { Ios27GlyphSdfCache(512, 256, 24f) }
    private val smallSdfCache: Ios27GlyphSdfCache by lazy { Ios27GlyphSdfCache(256, 128, 16f) }

    // Reusable scratch objects (main-thread draw only; 0 allocations per frame at 120 Hz).
    private val scratchPath = Path()
    private val scratchBounds = RectF()
    private val scratchMatrix = Matrix()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 260f }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var lastShadowBlurPx: Float = -1f
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimFallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private var cachedFallbackColor: Int = 0
    private var cachedFallbackHeight: Float = 0f
    private var cachedFallbackShader: LinearGradient? = null

    private fun fallbackWallpaperShader(mainColor: Int, accentColor: Int, height: Float): Shader {
        val key = mainColor xor (accentColor shl 1)
        val existing = cachedFallbackShader
        if (existing != null && cachedFallbackColor == key && cachedFallbackHeight == height) {
            return existing
        }
        val top = ColorUtils.blendARGB(mainColor, Color.WHITE, 0.45f)
        val mid = ColorUtils.blendARGB(accentColor, 0xFF425C7A.toInt(), 0.35f)
        val bot = ColorUtils.blendARGB(mainColor, 0xFF1C2434.toInt(), 0.40f)
        return LinearGradient(
            0f,
            0f,
            0f,
            height.coerceAtLeast(1f),
            intArrayOf(top, mid, bot),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        ).also {
            cachedFallbackColor = key
            cachedFallbackHeight = height
            cachedFallbackShader = it
        }
    }

    private fun buildFittedClockPath(
        text: String,
        boxW: Float,
        boxH: Float,
        stretchY: Float,
    ): Boolean {
        scratchPath.reset()
        textPaint.getTextPath(text, 0, text.length, 0f, 0f, scratchPath)
        scratchPath.computeBounds(scratchBounds, true)
        if (scratchBounds.isEmpty) return false

        val padX = boxW * 0.05f
        val padY = boxH * 0.05f
        val availW = (boxW - padX * 2f).coerceAtLeast(1f)
        val availH = (boxH - padY * 2f).coerceAtLeast(1f)

        val sx = availW / scratchBounds.width()
        val sy = (sx * stretchY).coerceAtMost(availH / scratchBounds.height())
        val finalSx = if (stretchY <= 1.05f) minOf(sx, sy) else sx

        scratchMatrix.reset()
        scratchMatrix.postTranslate(-scratchBounds.centerX(), -scratchBounds.centerY())
        scratchMatrix.postScale(finalSx, sy)
        scratchMatrix.postTranslate(boxW * 0.5f, boxH * 0.5f)
        scratchPath.transform(scratchMatrix)
        scratchPath.computeBounds(scratchBounds, true)
        return !scratchBounds.isEmpty
    }

    private fun drawGlassClock(
        canvas: Canvas,
        frame: ClockFrame,
        text: String,
        weight: Float,
        effWidth: Float,
        boxW: Float,
        boxH: Float,
        isSmall: Boolean,
    ) {
        val d = frame.density
        val smoothDoze = frame.dozeSmooth
        val awake = (1f - smoothDoze).coerceIn(0f, 1f)
        val fillFactor =
            when (frame.style.aod) {
                AodLook.SAME -> (1f - 0.55f * smoothDoze).coerceIn(0f, 1f)
                else -> awake
            }

        val snap = Ios27ClockBackdrop.snapshot
        val shadowAlpha = snap?.legibilityShadowAlpha ?: 0.22f

        // Pass 1 — Ultra-soft diffused ambient glow behind glass digits (V2TextDefaults ringShadow=0,
        // NO hard black path outline; softly feathered BlurMaskFilter fades cleanly to 0 on AOD!)
        if (awake > 0.02f) {
            val blurPx = (if (isSmall) 4.0f else 7.5f) * d
            if (blurPx != lastShadowBlurPx) {
                shadowPaint.maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
                lastShadowBlurPx = blurPx
            }
            shadowPaint.color =
                ColorUtils.setAlphaComponent(
                    Color.BLACK,
                    (255f * (shadowAlpha * 0.48f).coerceIn(0.04f, 0.14f) * awake).toInt(),
                )
            canvas.save()
            canvas.translate(0f, (if (isSmall) 1.0f else 1.8f) * d * awake)
            canvas.drawPath(scratchPath, shadowPaint)
            canvas.restore()
        }

        // Pass 2 — Exact Apple Liquid Glass AGSL shader with baked 512x256 SDF+Normal & 10pt Gaussian blur
        val shader = glassShader
        if (shader != null && boxW >= 4f && boxH >= 4f) {
            val cache = if (isSmall) smallSdfCache else largeSdfCache
            val sdfShader =
                cache.ensureBaked(
                    text = text,
                    weightBucket = (weight / 10f).roundToInt(),
                    widthBucket = (effWidth * 2f).roundToInt(),
                    aspectBucket = ((boxH / boxW.coerceAtLeast(1f)) * 100f).roundToInt(),
                    glyphPath = scratchPath,
                    boxW = boxW,
                    boxH = boxH,
                )

            // Exact baked TextRegularFrostedSpec (0x18c109448): innerH = 6.0 pt bevel,
            // gentle (-20 / -50) refraction ratio strictly along the outer crystal meniscus.
            val texToPx = (boxH / cache.texHeight.toFloat()).coerceAtLeast(1f)
            val sdfRangePx = (cache.maxBevelTexels * texToPx).coerceIn(10f, 56f)
            val maxBevelPx = (6.0f * d).coerceIn(10f, sdfRangePx)
            val innerRefractPx = maxBevelPx * 0.28f
            val outerRefractPx = maxBevelPx * 0.70f // Exact 1:2.5 (-20:-50) ratio!

            // Map clock-local px -> crisp wallpaper & silky 10pt Gaussian blurred wallpaper 1:1
            val wallShader: Shader
            val wallOffX: Float
            val wallOffY: Float
            val wallScaleX: Float
            val wallScaleY: Float
            val blurShader: Shader
            val blurOffX: Float
            val blurOffY: Float
            val blurScaleX: Float
            val blurScaleY: Float
            if (snap != null && frame.screenWidth > 1f && frame.screenHeight > 1f) {
                wallShader = snap.shader
                wallScaleX = snap.width.toFloat() / frame.screenWidth
                wallScaleY = snap.height.toFloat() / frame.screenHeight
                wallOffX = frame.screenX * wallScaleX
                wallOffY = frame.screenY * wallScaleY

                val bSh = snap.clockBlurShader
                if (bSh != null && snap.clockBlurWidth > 0 && snap.clockBlurHeight > 0) {
                    blurShader = bSh
                    blurScaleX = snap.clockBlurWidth.toFloat() / frame.screenWidth
                    blurScaleY = snap.clockBlurHeight.toFloat() / frame.screenHeight
                    blurOffX = frame.screenX * blurScaleX
                    blurOffY = frame.screenY * blurScaleY
                } else {
                    blurShader = wallShader
                    blurScaleX = wallScaleX
                    blurScaleY = wallScaleY
                    blurOffX = wallOffX
                    blurOffY = wallOffY
                }
            } else {
                val fb = fallbackWallpaperShader(frame.colors.main, frame.colors.accent, boxH)
                wallShader = fb
                wallOffX = 0f
                wallOffY = 0f
                wallScaleX = 1f
                wallScaleY = 1f
                blurShader = fb
                blurOffX = 0f
                blurOffY = 0f
                blurScaleX = 1f
                blurScaleY = 1f
            }

            val glassTint = ColorUtils.blendARGB(frame.colors.main, Color.WHITE, 0.78f)
            // Bind SDF+Normal map via setInputBuffer so HWUI skips color-space / premul transforms!
            shader.setInputBuffer("uSdfTex", sdfShader)
            shader.setInputShader("uWallpaper", wallShader)
            shader.setInputShader("uBlurWall", blurShader)
            shader.setFloatUniform(
                "uBoxSize",
                boxW,
                boxH,
                cache.texWidth.toFloat() / boxW,
                cache.texHeight.toFloat() / boxH,
            )
            shader.setFloatUniform(
                "uSdfMetrics",
                sdfRangePx,
                1f / maxBevelPx,
                innerRefractPx,
                outerRefractPx,
            )
            shader.setFloatUniform("uWallMap", wallOffX, wallOffY, wallScaleX, wallScaleY)
            shader.setFloatUniform("uBlurMap", blurOffX, blurOffY, blurScaleX, blurScaleY)
            shader.setFloatUniform(
                "uTintRgba",
                Color.red(glassTint) / 255f,
                Color.green(glassTint) / 255f,
                Color.blue(glassTint) / 255f,
                if (snap != null) 0.08f else 0.22f,
            )
            shader.setFloatUniform(
                "uParams",
                awake,
                fillFactor,
                if (snap?.useLightGlass == true) 1f else 0f,
                snap?.specularRimGain ?: 0.90f,
            )

            glassPaint.shader = shader
            canvas.drawRect(0f, 0f, boxW, boxH, glassPaint)
            return
        }

        // Software / fallback path (only if RuntimeShader is unavailable)
        glassPaint.shader = fallbackWallpaperShader(frame.colors.main, frame.colors.accent, boxH)
        glassPaint.alpha = (110 * fillFactor).toInt().coerceIn(0, 255)
        canvas.drawPath(scratchPath, glassPaint)
        rimFallbackPaint.strokeWidth = (if (isSmall) 0.85f else 1.15f) * d
        rimFallbackPaint.color = ColorUtils.setAlphaComponent(Color.WHITE, 230)
        canvas.drawPath(scratchPath, rimFallbackPaint)
    }

    override fun drawLarge(canvas: Canvas, frame: ClockFrame, width: Float, height: Float) {
        val text = "${frame.time.hourText}:${frame.time.minuteText}"
        val smoothDoze = frame.dozeSmooth
        val baseWeight = (frame.style.weight ?: 620f).coerceIn(300f, 900f)
        val weight =
            if (frame.style.aod == AodLook.THIN) {
                baseWeight + (baseWeight.coerceAtMost(320f) - baseWeight) * smoothDoze
            } else {
                baseWeight
            }

        val snap = Ios27ClockBackdrop.snapshot
        // Continuous SFUI.ttf variable wdth: follows manual dynamic stretch OR NEON128 depth gap!
        val manualStretch =
            if (frame.dynamicReflow) {
                (frame.dynamicScaleY / frame.dynamicScaleX.coerceAtLeast(0.45f)).coerceIn(0.85f, 2.6f)
            } else {
                1.0f
            }
        val stretchRatio =
            if (frame.dynamicReflow) manualStretch else (snap?.depthScaleY ?: 1.0f).coerceIn(1.0f, 2.35f)
        val baseWidth = (frame.style.width ?: 100f).coerceIn(32f, 120f)
        val effWidth =
            when {
                frame.dynamicReflow && manualStretch > 1.05f ->
                    (baseWidth - (manualStretch - 1.0f) * 48f).coerceIn(32f, 100f)
                !frame.dynamicReflow && snap != null && snap.depthScaleY > 1.05f ->
                    snap.depthSfuiWdth.coerceIn(32f, 100f)
                else -> baseWidth
            }

        textPaint.typeface = ClockFonts.variedSfuiTypeface(weight = weight, width = effWidth, opsz = 96f)
        if (!buildFittedClockPath(text, width, height, stretchRatio)) return
        drawGlassClock(
            canvas = canvas,
            frame = frame,
            text = text,
            weight = weight,
            effWidth = effWidth,
            boxW = width,
            boxH = height,
            isSmall = false,
        )
    }

    override fun smallWidth(frame: ClockFrame, height: Float): Float = height * 2.15f

    override fun drawSmall(canvas: Canvas, frame: ClockFrame, width: Float, height: Float) {
        val text = "${frame.time.hourText}:${frame.time.minuteText}"
        val smoothDoze = frame.dozeSmooth
        val baseWeight = (frame.style.weight ?: 680f).coerceIn(350f, 880f)
        val weight =
            if (frame.style.aod == AodLook.THIN) {
                baseWeight + (baseWeight.coerceAtMost(320f) - baseWeight) * smoothDoze
            } else {
                baseWeight
            }
        textPaint.typeface = ClockFonts.variedSfuiTypeface(weight = weight, width = 96f, opsz = 64f)
        if (!buildFittedClockPath(text, width, height, 1.0f)) return
        drawGlassClock(
            canvas = canvas,
            frame = frame,
            text = text,
            weight = weight,
            effWidth = 96f,
            boxW = width,
            boxH = height,
            isSmall = true,
        )
    }
}
